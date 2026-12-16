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

package me.ahoo.wow.query.dataset

import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.annotation.ExperimentalWowApi
import me.ahoo.wow.api.annotation.InternalWowApi
import me.ahoo.wow.api.caller.Caller
import me.ahoo.wow.api.query.QueryField
import me.ahoo.wow.api.query.annotation.SensitivityLevel
import me.ahoo.wow.api.read.DatasetName
import me.ahoo.wow.query.descriptor.SemanticMetricDescriptor
import me.ahoo.wow.query.index.QueryIndexDeclaration
import me.ahoo.wow.query.schema.DeclarationValue
import me.ahoo.wow.query.schema.MaskRule
import me.ahoo.wow.query.schema.MaskStrategyResolver
import me.ahoo.wow.query.schema.QueryFieldDeclarationBuilder
import me.ahoo.wow.query.schema.QueryMask
import me.ahoo.wow.query.schema.QuerySchemaDeclaration
import me.ahoo.wow.query.schema.QuerySchemaDeclarationBuilder
import me.ahoo.wow.query.schema.Reference
import me.ahoo.wow.query.schema.valueOr
import me.ahoo.wow.spi.json.WowJson
import tools.jackson.databind.node.ObjectNode

/**
 * The aggregate whose access policy decides which of a dataset's rows a caller reads: each row is of one [aggregate],
 * the one whose id its [id] column holds. The rows are read as the aggregate's current access attributes let the
 * caller read it, whatever the row recorded when it was written.
 */
@ExperimentalWowApi
class QueryDatasetAccess @InternalWowApi constructor(val aggregate: AggregateType, val id: QueryField<*>) {
    override fun equals(other: Any?): Boolean =
        this === other || other is QueryDatasetAccess && aggregate == other.aggregate && id == other.id

    override fun hashCode(): Int = listOf(aggregate, id).hashCode()

    override fun toString(): String = "QueryDatasetAccess(aggregate=$aggregate, id=$id)"

    companion object {
        /** A [QueryDatasetAccess] of the given values. */
        @JvmStatic
        fun of(aggregate: AggregateType, id: QueryField<*>): QueryDatasetAccess = QueryDatasetAccess(aggregate, id)
    }
}

/**
 * Which columns of a dataset hold its caller scope: the [tenant] (or, for a [tenantless] dataset, none), the
 * [owner] and the [space]; and, when its rows are an aggregate's, the [access] of that aggregate. A dataset either
 * names its tenant column or declares that it is tenantless, never both.
 */
@ExperimentalWowApi
class QueryDatasetScope @InternalWowApi constructor(
    val tenant: QueryField<*>? = null,
    val owner: QueryField<*>? = null,
    val space: QueryField<*>? = null,
    /**
     * The dataset has no tenant column: every record belongs to the default tenant ([Caller.DEFAULT_TENANT]), whose
     * callers read it; not the platform tenant ([Caller.PLATFORM_TENANT]).
     */
    val tenantless: Boolean = false,
    /** The aggregate whose access policy decides the rows a caller reads; null for none. */
    val access: QueryDatasetAccess? = null,
    /** Governed aggregate sources participating in a compiled wide-table dataset; empty for none. */
    val accessSources: List<QueryDatasetAccessSource> = emptyList(),
) {
    init {
        require((tenant != null) != tenantless) {
            "A dataset declares either its tenant column or that it is tenantless, and not both."
        }
        val aliases = accessSources.map { it.alias }
        require(aliases.size == aliases.toSet().size) {
            "Dataset access sources must have unique aliases, not $aliases."
        }
    }

    /** The one tenant every record of a [tenantless] dataset belongs to; `null` for a dataset with a tenant column. */
    val fixedTenantId: String?
        get() = if (tenantless) Caller.DEFAULT_TENANT else null

    /** Every column this scope names. */
    val fields: List<QueryField<*>>
        get() = listOfNotNull(tenant, owner, space, access?.id)

    companion object {
        /** A [QueryDatasetScope] of the given values. */
        @JvmStatic
        @JvmOverloads
        fun of(
            tenant: QueryField<*>? = null,
            owner: QueryField<*>? = null,
            space: QueryField<*>? = null,
            tenantless: Boolean = false,
            access: QueryDatasetAccess? = null,
            accessSources: List<QueryDatasetAccessSource> = emptyList(),
        ): QueryDatasetScope = QueryDatasetScope(tenant, owner, space, tenantless, access, accessSources.toList())
    }

    override fun equals(other: Any?): Boolean =
        this === other || other is QueryDatasetScope && valueFields() == other.valueFields()

    override fun hashCode(): Int = valueFields().hashCode()

    override fun toString(): String =
        "QueryDatasetScope(tenant=$tenant, owner=$owner, space=$space, tenantless=$tenantless, access=$access, " +
            "accessSources=$accessSources)"

    private fun valueFields(): List<Any?> = listOf(tenant, owner, space, tenantless, access, accessSources)
}

/**
 * A dataset (the `DATASET` query model): a table-like record set, such as a BI wide table or the ClickHouse Sink's
 * `_state_flat` view, declared at runtime or in a file rather than in the Manifest.
 * Its fields are its [declaration], at the record root; its record layout is its [profile].
 *
 * [name] is `{context}.{dataset}`: a dataset takes a name slot of its context, beside that context's aggregates, and
 * the query engine keys it as it keys an aggregate type. [storage] is the backend's binding of the dataset (a
 * ClickHouse table, say), opaque to the core: its dataset's [QueryBindings][me.ahoo.wow.query.backend.QueryBindings] read it.
 *
 * A dataset whose [unavailable] names a reason is served but cannot be queried: each of its queries and its
 * descriptor are answered `wow.query.dataset-unavailable` (HTTP 409) with that reason, fixed words such as
 * `needs revision` (7.2b-2), instead of reading a table that may no longer hold what it declares.
 *
 * Its [lineage] says where its protection comes from: by default its source's, so that the engine masks a column its
 * table's source protects whether the declaration marks it `sensitive` or not ([QueryDatasetLineage]).
 */
@ExperimentalWowApi
class QueryDataset @InternalWowApi constructor(
    val name: AggregateType,
    val scope: QueryDatasetScope,
    val declaration: QuerySchemaDeclaration,
    /**
     * The column that identifies one record: the target of id filters and the tie-breaker of every cursor. Compared
     * raw, so a dataset whose declaration or [lineage] protects it is refused, and a model whose schema does cannot be
     * queried.
     */
    val identity: QueryField<*>? = null,
    /**
     * When the record last changed: the default `orderBy` of FIRST and LAST metrics. Compared raw, and refused
     * protected as [identity] is.
     */
    val eventTime: QueryField<*>? = null,
    val title: String? = null,
    val storage: ObjectNode = WowJson.mapper.createObjectNode(),
    /** Why the dataset cannot be queried now, or `null` when it can. */
    val unavailable: String? = null,
    /** Where its protection comes from: its table's source by default. */
    val lineage: QueryDatasetLineage = QueryDatasetLineage.SOURCE,
    /** Human-readable description of the dataset, when declared. */
    val description: String? = null,
    /** Discovery tags for grouping and filtering datasets (`GET /wow/dataset?tag=`). */
    tags: List<String> = emptyList(),
    /** Predefined business metrics (KPIs) published at the top level of `QueryModelDescriptor.metrics`. */
    metrics: List<SemanticMetricDescriptor> = emptyList(),
    /** Optional logical column groups (`FieldDescriptor.group`), by logical field path. */
    fieldGroups: Map<QueryField<*>, String> = emptyMap(),
    /** Optional explicit exact-number text marks (`FieldDescriptor.exactNumber`), by logical field path. */
    exactNumbers: Map<QueryField<*>, Boolean> = emptyMap(),
) {
    /** The dataset backend provider type declared in `storage.backend`, or `null` when omitted. */
    val backend: String?
        get() = storage.get(STORAGE_BACKEND)?.takeIf { it.isString }?.stringValue()?.takeIf(String::isNotBlank)

    /** Discovery tags for grouping and filtering datasets (`GET /wow/dataset?tag=`). */
    val tags: List<String> = java.util.List.copyOf(tags)

    /** Predefined business metrics (KPIs) published at the top level of `QueryModelDescriptor.metrics`. */
    val metrics: List<SemanticMetricDescriptor> = java.util.List.copyOf(metrics)

    /** Optional logical column groups (`FieldDescriptor.group`), by logical field path. */
    val fieldGroups: Map<QueryField<*>, String> = java.util.Collections.unmodifiableMap(LinkedHashMap(fieldGroups))

    /** Optional explicit exact-number text marks (`FieldDescriptor.exactNumber`), by logical field path. */
    val exactNumbers: Map<QueryField<*>, Boolean> = java.util.Collections.unmodifiableMap(LinkedHashMap(exactNumbers))

    /** This dataset, [unavailable] for [reason] now, or available again with null. */
    fun withUnavailable(reason: String?): QueryDataset = QueryDataset(
        name = name,
        scope = scope,
        declaration = declaration,
        identity = identity,
        eventTime = eventTime,
        title = title,
        storage = storage,
        unavailable = reason,
        lineage = lineage,
        description = description,
        tags = tags,
        metrics = metrics,
        fieldGroups = fieldGroups,
        exactNumbers = exactNumbers,
    )

    /** This dataset with the fields [declaration] declares: its source's protection given to its own. */
    internal fun withDeclaration(declaration: QuerySchemaDeclaration): QueryDataset = QueryDataset(
        name = name,
        scope = scope,
        declaration = declaration,
        identity = identity,
        eventTime = eventTime,
        title = title,
        storage = storage,
        unavailable = unavailable,
        lineage = lineage,
        description = description,
        tags = tags,
        metrics = metrics,
        fieldGroups = fieldGroups,
        exactNumbers = exactNumbers,
    )

    /** This dataset with the reserved [STORAGE_BACKEND] key removed from [storage], for backend delegation. */
    internal fun withoutStorageBackend(): QueryDataset {
        if (!storage.has(STORAGE_BACKEND)) return this
        val stripped = storage.deepCopy().apply { remove(STORAGE_BACKEND) }
        return QueryDataset(
            name = name,
            scope = scope,
            declaration = declaration,
            identity = identity,
            eventTime = eventTime,
            title = title,
            storage = stripped,
            unavailable = unavailable,
            lineage = lineage,
            description = description,
            tags = tags,
            metrics = metrics,
            fieldGroups = fieldGroups,
            exactNumbers = exactNumbers,
        )
    }

    init {
        require(unavailable == null || unavailable.isNotBlank()) { "Dataset [$name] names why it is unavailable." }
        if (storage.has(STORAGE_BACKEND)) {
            val backendNode = storage.get(STORAGE_BACKEND)
            require(backendNode.isString && backendNode.stringValue().isNotBlank()) {
                "Dataset [$name] storage [$STORAGE_BACKEND] must be a non-blank string."
            }
        }
        this.tags.forEach { require(it.isNotBlank()) { "Dataset [$name] declares a blank tag." } }
        require(this.metrics.map { it.name }.distinct().size == this.metrics.size) {
            "Dataset [$name] repeats a semantic metric name."
        }
        val declared = declaration.fields.keys
        require(declared.isNotEmpty()) { "Dataset [$name] declares no field." }
        require(DatasetAccess.FIELD !in declared) {
            "Dataset [$name] declares [${DatasetAccess.FIELD}], the name of its aggregate's access attributes."
        }
        declared.firstOrNull {
            it.path.startsWith(DatasetAccess.HIDDEN_COLUMN_PREFIX) ||
                it.path.startsWith(DatasetAccess.ALIAS_FIELD_PREFIX)
        }?.let { forbidden ->
            throw IllegalArgumentException(
                "Dataset [$name] declares reserved hidden access column [$forbidden]: " +
                    "columns starting with [${DatasetAccess.HIDDEN_COLUMN_PREFIX}] or " +
                    "[${DatasetAccess.ALIAS_FIELD_PREFIX}] must never be exposed.",
            )
        }
        (scope.fields + listOfNotNull(identity, eventTime) + this.fieldGroups.keys + this.exactNumbers.keys)
            .forEach { field ->
                require(field in declared) { "Dataset [$name] names undeclared field [$field]." }
            }
        this.fieldGroups.forEach { (field, group) ->
            require(group.isNotBlank()) { "Dataset [$name] declares a blank group for field [$field]." }
        }
        require(declaration.indexes.map { it.name }.distinct().size == declaration.indexes.size) {
            "Dataset [$name] repeats an index name."
        }
        declaration.indexes.forEach { index ->
            index.keys.forEach { key ->
                require(QueryField(key) in declared) {
                    "Dataset [$name] index [${index.name}] names undeclared field [$key]."
                }
            }
        }
        val seenAliases = mutableSetOf<QueryField<*>>()
        declaration.fields.forEach { (field, value) ->
            value.aliases.valueOr(emptySet()).forEach { alias ->
                require(alias !in declared) {
                    "Dataset [$name] field [$field] alias [$alias] names another declared field."
                }
                require(seenAliases.add(alias)) {
                    "Dataset [$name] field [$field] repeats alias [$alias]."
                }
            }
        }
        // Checked again on the declaration its lineage gives it ([withDeclaration]): what its source protects counts.
        requireUnprotected(
            QueryDatasetProperties.IDENTITY,
            identity,
            "in id filters and as the tie-breaker of every list, page and cursor",
        )
        requireUnprotected(QueryDatasetProperties.EVENT_TIME, eventTime, "as the order of FIRST and LAST metrics")
    }

    /**
     * Refuses [field], the column of [role], when a field declared at its path, above it or inside it is sensitive, as
     * the compiled schema protects a field by each of them: a dataset compares the column raw, as [compared] says.
     */
    private fun requireUnprotected(role: String, field: QueryField<*>?, compared: String) {
        field ?: return
        val (sensitive, rule) = declaration.fields.entries.firstNotNullOfOrNull { (declared, value) ->
            (value.maskRule as? DeclarationValue.Set)?.value?.takeIf { declared.overlaps(field) }
                ?.let { declared to it }
        } ?: return
        throw IllegalArgumentException(
            "Dataset [$name] names [$field] as its $role, but [$sensitive] is sensitive (${rule.level}), as its " +
                "declaration marks it or its table's source protects it: the $role column cannot be sensitive nor " +
                "hold a sensitive value, since a dataset compares it raw, $compared. Name as its $role a column " +
                "that holds no sensitive value.",
        )
    }

    /** The record layout of this dataset: its identity, event time and scope columns. */
    @InternalWowApi
    val profile: DatasetQueryModelProfile by lazy { DatasetQueryModelProfile(this) }

    /** This dataset's [DatasetName] (`context.dataset`). */
    val datasetName: DatasetName get() = DatasetName.of(name.context, name.name)

    /** The dataset's declared `Reference` fields in stable path order. */
    @InternalWowApi
    fun referenceFields(): List<DatasetReferenceDeclaration> =
        declaration.fields.entries.sortedBy { it.key.path }.mapNotNull { (field, value) ->
            val reference = value.semanticType.valueOr(null) as? Reference ?: return@mapNotNull null
            val context = reference.contextName ?: return@mapNotNull null
            val aggregate = reference.aggregateName ?: return@mapNotNull null
            DatasetReferenceDeclaration(
                field = field.path,
                label = value.title.valueOr(null),
                context = context,
                aggregate = aggregate,
                tenantField = reference.tenantField,
            )
        }

    companion object {
        /** Optional reserved key in [storage] selecting a [QueryDatasetProvider] by its `type`. */
        const val STORAGE_BACKEND: String = "backend"

        /** The dataset [block] declares under [name]. */
        @JvmStatic
        fun of(name: AggregateType, block: QueryDatasetBuilder.() -> Unit): QueryDataset =
            QueryDatasetBuilder(name).apply(block).build()

        /** The dataset [block] declares under [name]. */
        @JvmStatic
        fun of(name: DatasetName, block: QueryDatasetBuilder.() -> Unit): QueryDataset =
            QueryDatasetBuilder(name).apply(block).build()

        /**
         * The dataset [document] declares under [name], in the format of a dataset file ([QueryDatasetProperties]);
         * an [IllegalArgumentException] says what is wrong with it.
         */
        @JvmStatic
        fun parse(name: AggregateType, document: String): QueryDataset = parseDatasetDocument(name, document)

        /**
         * The dataset [document] declares under [name], in the format of a dataset file ([QueryDatasetProperties]);
         * an [IllegalArgumentException] says what is wrong with it.
         */
        @JvmStatic
        fun parse(name: DatasetName, document: String): QueryDataset =
            parseDatasetDocument(name.toAggregateType(), document)

        /** The dataset name `{context}.{dataset}`: the context is everything before the last dot. */
        @JvmStatic
        fun nameOf(name: String): AggregateType {
            val separator = name.lastIndexOf('.')
            require(separator > 0 && separator < name.length - 1) {
                "Dataset name [$name] must be {context}.{dataset}."
            }
            return AggregateType(name.substring(0, separator), name.substring(separator + 1))
        }
    }

    override fun equals(other: Any?): Boolean =
        this === other || other is QueryDataset && valueFields() == other.valueFields()

    override fun hashCode(): Int = valueFields().hashCode()

    override fun toString(): String =
        "QueryDataset(name=$name, scope=$scope, declaration=$declaration, identity=$identity, eventTime=$eventTime, " +
            "title=$title, storage=$storage, unavailable=$unavailable, lineage=$lineage, description=$description, " +
            "tags=$tags, metrics=$metrics, fieldGroups=$fieldGroups, exactNumbers=$exactNumbers)"

    private fun valueFields(): List<Any?> = listOf(
        name,
        scope,
        declaration,
        identity,
        eventTime,
        title,
        storage,
        unavailable,
        lineage,
        description,
        tags,
        metrics,
        fieldGroups,
        exactNumbers,
    )
}

/** Declares a [QueryDataset] in code: its profile columns, its fields and their sensitivity. */
@ExperimentalWowApi
class QueryDatasetBuilder(private val name: AggregateType) {
    constructor(name: DatasetName) : this(name.toAggregateType())
    private var tenant: QueryField<*>? = null
    private var tenantless: Boolean = false
    private var owner: QueryField<*>? = null
    private var space: QueryField<*>? = null
    private var access: QueryDatasetAccess? = null
    private val accessSources = mutableListOf<QueryDatasetAccessSource>()
    private var identity: QueryField<*>? = null
    private var eventTime: QueryField<*>? = null
    private var title: String? = null
    private var description: String? = null
    private val tags = linkedSetOf<String>()
    private val metrics = mutableListOf<SemanticMetricDescriptor>()
    private val fieldGroups = linkedMapOf<QueryField<*>, String>()
    private val exactNumbers = linkedMapOf<QueryField<*>, Boolean>()
    private var storage: ObjectNode = WowJson.mapper.createObjectNode()
    private var lineage: QueryDatasetLineage = QueryDatasetLineage.SOURCE
    private val fields = QuerySchemaDeclarationBuilder()
    private val indexes = mutableListOf<QueryIndexDeclaration>()
    private val sensitive = linkedMapOf<QueryField<*>, MaskRule>()

    fun tenant(field: String) {
        tenant = QueryField(field)
    }

    /** Declares the dataset tenantless: its table has no tenant column ([QueryDatasetScope.tenantless]). */
    fun tenantless() {
        tenantless = true
    }

    fun owner(field: String) {
        owner = QueryField(field)
    }

    fun space(field: String) {
        space = QueryField(field)
    }

    /** The rows are of the aggregate [aggregate] (`context.aggregate`), whose id column [id] holds: its policy decides. */
    fun access(aggregate: String, id: String) {
        access = QueryDatasetAccess(QueryDataset.nameOf(aggregate), QueryField(id))
    }

    /** Adds a governed aggregate source binding ([QueryDatasetAccessSource]) to this dataset's scope. */
    fun accessSource(source: QueryDatasetAccessSource) {
        accessSources += source
    }

    fun identity(field: String) {
        identity = QueryField(field)
    }

    fun eventTime(field: String) {
        eventTime = QueryField(field)
    }

    fun title(value: String) {
        title = value
    }

    /** Human-readable description of the dataset. */
    fun description(value: String) {
        description = value
    }

    /** Discovery tags for grouping and filtering datasets (`GET /wow/dataset?tag=`). */
    fun tags(vararg values: String) {
        values.forEach { tags += it.trim() }
    }

    /** Discovery tags for grouping and filtering datasets (`GET /wow/dataset?tag=`). */
    fun tags(values: Collection<String>) {
        values.forEach { tags += it.trim() }
    }

    /** Adds a predefined business metric (KPI) published in `QueryModelDescriptor.metrics`. */
    fun metric(value: SemanticMetricDescriptor) {
        metrics += value
    }

    /** Assigns a logical column group name (`FieldDescriptor.group`) to [field]. */
    fun fieldGroup(field: String, group: String) {
        fieldGroups[QueryField(field)] = group
    }

    /** Sets the explicit exact-number text contract (`FieldDescriptor.exactNumber`) on [field]. */
    @JvmOverloads
    fun exactNumber(field: String, exact: Boolean = true) {
        exactNumbers[QueryField(field)] = exact
    }

    /** The backend's binding of the dataset, such as `{"table": "db.shop__order__state_flat"}`. */
    fun storage(value: ObjectNode) {
        storage = value
    }

    /** Where the dataset's protection comes from: its table's source unless set ([QueryDatasetLineage]). */
    fun lineage(value: QueryDatasetLineage) {
        lineage = value
    }

    fun field(field: String, block: QueryFieldDeclarationBuilder.() -> Unit) = fields.field(field, block)

    /** Declares an index over [keys] (all ascending) on this dataset. */
    fun index(name: String, vararg keys: String) {
        index(name, keys.toList())
    }

    /** Declares an index over [keys], with optional [descending] tail keys, on this dataset. */
    @JvmOverloads
    fun index(name: String, keys: List<String>, descending: Set<String> = emptySet()) {
        indexes += QueryIndexDeclaration(name, keys, descending)
    }

    /**
     * Masks [field] in results and restricts how it is compared, as `x-wow-sensitive` does on a Manifest state field;
     * a custom [QueryMask.Strategy] is resolved by [resolver].
     */
    fun sensitive(
        field: String,
        level: SensitivityLevel,
        mask: QueryMask = QueryMask.FULL,
        resolver: MaskStrategyResolver = MaskStrategyResolver.NONE,
    ) {
        sensitive[QueryField(field)] = MaskRule(level, mask, resolver)
    }

    fun build(): QueryDataset {
        val declared = fields.build().fields
        sensitive.keys.forEach { require(it in declared) { "Dataset [$name] masks undeclared field [$it]." } }
        val masked = declared.mapValues { (field, declaration) ->
            sensitive[field]?.let { declaration.copy(maskRule = DeclarationValue.Set(it)) } ?: declaration
        }
        require(tenant != null || tenantless) {
            "Dataset [$name] must declare its tenant field or that it is tenantless."
        }
        return QueryDataset(
            name = name,
            scope = QueryDatasetScope(
                tenant = tenant,
                owner = owner,
                space = space,
                tenantless = tenantless,
                access = access,
                accessSources = accessSources.toList(),
            ),
            declaration = QuerySchemaDeclaration(masked, indexes.toList()),
            identity = identity,
            eventTime = eventTime,
            title = title,
            storage = storage,
            lineage = lineage,
            description = description,
            tags = tags.toList(),
            metrics = metrics.toList(),
            fieldGroups = fieldGroups,
            exactNumbers = exactNumbers,
        )
    }
}

/** One declared `Reference` field on a [QueryDataset], used by the HTTP row-actions discovery layer. */
@InternalWowApi
data class DatasetReferenceDeclaration(
    val field: String,
    val label: String?,
    val context: String,
    val aggregate: String,
    val tenantField: String?,
) {
    val type: AggregateType get() = AggregateType(context, aggregate)
}

/** Whether this field is [other], above it or inside it: one protects the other. */
private fun QueryField<*>.overlaps(other: QueryField<*>): Boolean =
    this == other || path.startsWith("${other.path}.") || other.path.startsWith("$path.")

/** Bridges a [DatasetName] to the internal [AggregateType] key used by `QueryEngine` and `QueryGateway`. */
@InternalWowApi
@OptIn(ExperimentalWowApi::class)
fun DatasetName.toAggregateType(): AggregateType = AggregateType(context, name)

/** The [DatasetName] of the dataset served by this gateway. */
@InternalWowApi
@OptIn(ExperimentalWowApi::class)
val DatasetQueryGateway.datasetName: DatasetName
    get() = dataset.datasetName

/** The gateway of dataset [name], or `null` when this node serves no such dataset. */
@InternalWowApi
@OptIn(ExperimentalWowApi::class)
operator fun DatasetQueryGateways.get(name: DatasetName): DatasetQueryGateway? = get(name.toAggregateType())
