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
import me.ahoo.wow.api.query.AggregationMetric
import me.ahoo.wow.api.query.QueryField
import me.ahoo.wow.api.query.QueryValueKind
import me.ahoo.wow.api.query.annotation.SensitivityLevel
import me.ahoo.wow.api.wire.WireNames
import me.ahoo.wow.query.dataset.QueryDatasetProperties.ALIASES
import me.ahoo.wow.query.dataset.QueryDatasetProperties.DEPRECATED
import me.ahoo.wow.query.dataset.QueryDatasetProperties.DESCENDING
import me.ahoo.wow.query.dataset.QueryDatasetProperties.DESCRIPTION
import me.ahoo.wow.query.dataset.QueryDatasetProperties.ENUM
import me.ahoo.wow.query.dataset.QueryDatasetProperties.ENUM_DESCRIPTION
import me.ahoo.wow.query.dataset.QueryDatasetProperties.ENUM_VALUE
import me.ahoo.wow.query.dataset.QueryDatasetProperties.EXACT_NUMBER
import me.ahoo.wow.query.dataset.QueryDatasetProperties.FIELDS
import me.ahoo.wow.query.dataset.QueryDatasetProperties.GROUP
import me.ahoo.wow.query.dataset.QueryDatasetProperties.INDEXES
import me.ahoo.wow.query.dataset.QueryDatasetProperties.ITEMS
import me.ahoo.wow.query.dataset.QueryDatasetProperties.KEYS
import me.ahoo.wow.query.dataset.QueryDatasetProperties.KIND
import me.ahoo.wow.query.dataset.QueryDatasetProperties.MESSAGE
import me.ahoo.wow.query.dataset.QueryDatasetProperties.METRIC
import me.ahoo.wow.query.dataset.QueryDatasetProperties.METRICS
import me.ahoo.wow.query.dataset.QueryDatasetProperties.NAME
import me.ahoo.wow.query.dataset.QueryDatasetProperties.NULLABLE
import me.ahoo.wow.query.dataset.QueryDatasetProperties.PROPERTIES
import me.ahoo.wow.query.dataset.QueryDatasetProperties.SEMANTIC
import me.ahoo.wow.query.dataset.QueryDatasetProperties.TAGS
import me.ahoo.wow.query.dataset.QueryDatasetProperties.TITLE
import me.ahoo.wow.query.dataset.QueryDatasetProperties.TYPES
import me.ahoo.wow.query.dataset.QueryDatasetProperties.VALUES
import me.ahoo.wow.query.descriptor.SemanticMetricDescriptor
import me.ahoo.wow.query.index.QueryIndexDeclaration
import me.ahoo.wow.query.json.QueryJson
import me.ahoo.wow.query.schema.DeclarationValue
import me.ahoo.wow.query.schema.MaskRule
import me.ahoo.wow.query.schema.QueryDeprecation
import me.ahoo.wow.query.schema.QueryFieldDeclaration
import me.ahoo.wow.query.schema.QueryMask
import me.ahoo.wow.query.schema.QuerySchemaDeclaration
import me.ahoo.wow.query.schema.QuerySemanticType
import me.ahoo.wow.query.schema.QueryValueType
import me.ahoo.wow.query.schema.requireQueryPathSegment
import tools.jackson.core.JacksonException
import tools.jackson.databind.JsonNode
import tools.jackson.databind.node.ObjectNode

/**
 * The properties of a dataset file, the 9.x format:
 *
 * ```json
 * {
 *   "title": "Orders",
 *   "identity": "id",
 *   "eventTime": "commit_time",
 *   "scope": {
 *     "tenant": "tenant_id", "owner": "owner_id", "space": "space_id",
 *     "access": { "aggregate": "shop.order", "id": "order_id" }
 *   },
 *   "storage": { "table": "db.shop__order__state_flat" },
 *   "lineage": "source",
 *   "fields": {
 *     "id": { "types": ["string"], "nullable": false },
 *     "phone": { "types": ["string"], "sensitive": { "level": "confidential", "keepSuffix": 4 } }
 *   }
 * }
 * ```
 *
 * `scope` names either the `tenant` column or `"tenantless": true`; its `access`, when the rows are an aggregate's,
 * names the aggregate (`context.aggregate`) whose access policy decides the rows a caller reads and the column holding
 * each row's aggregate id ([QueryDatasetAccess]). A field is a query schema declaration (`kind`,
 * `types`, `nullable`, `enum`, `semantic`, `description`, `properties`, `items`, `values`) and may also declare its
 * sensitivity (`sensitive`: `level`, `keepPrefix`, `keepSuffix`). `storage` is the backend's opaque binding.
 *
 * `lineage` says where its protection comes from ([QueryDatasetLineage]): `source`, the default, masks each column
 * its table's source protects, at least as strictly as the source; `none` asserts the table holds no value a state
 * marks sensitive, for a table whose source the backend cannot tell.
 */
@ExperimentalWowApi
internal object QueryDatasetProperties {
    const val TITLE = "title"
    const val IDENTITY = "identity"
    const val EVENT_TIME = "eventTime"
    const val SCOPE = "scope"
    const val TENANT = "tenant"
    const val TENANTLESS = "tenantless"
    const val OWNER = "owner"
    const val SPACE = "space"
    const val ACCESS = "access"
    const val AGGREGATE = "aggregate"
    const val ID = "id"
    const val STORAGE = "storage"
    const val LINEAGE = "lineage"
    const val FIELDS = "fields"
    const val SENSITIVE = "sensitive"
    const val LEVEL = "level"
    const val KEEP_PREFIX = "keepPrefix"
    const val KEEP_SUFFIX = "keepSuffix"
    const val REDACT = "redact"
    const val KIND = "kind"
    const val TYPES = "types"
    const val NULLABLE = "nullable"
    const val ENUM = "enum"
    const val ENUM_VALUE = "value"
    const val ENUM_DESCRIPTION = "description"
    const val SEMANTIC = "semantic"
    const val DESCRIPTION = "description"
    const val PROPERTIES = "properties"
    const val ITEMS = "items"
    const val VALUES = "values"
    const val TAGS = "tags"
    const val METRICS = "metrics"
    const val NAME = "name"
    const val METRIC = "metric"
    const val GROUP = "group"
    const val EXACT_NUMBER = "exactNumber"
    const val ALIASES = "aliases"
    const val DEPRECATED = "deprecated"
    const val MESSAGE = "message"
    const val INDEXES = "indexes"
    const val KEYS = "keys"
    const val DESCENDING = "descending"

    internal val ROOT = setOf(
        TITLE,
        DESCRIPTION,
        TAGS,
        METRICS,
        IDENTITY,
        EVENT_TIME,
        SCOPE,
        STORAGE,
        LINEAGE,
        INDEXES,
        FIELDS,
    )
    internal val METRIC_PROPERTIES = setOf(NAME, TITLE, DESCRIPTION, METRIC, SEMANTIC, GROUP)
    internal val DEPRECATED_PROPERTIES = setOf(MESSAGE)
    internal val INDEX_PROPERTIES = setOf(NAME, KEYS, DESCENDING)

    /** The lineages a file may state: [QueryDatasetLineage.DECLARED] is the analytics catalog's alone. */
    internal val FILE_LINEAGES = listOf(QueryDatasetLineage.SOURCE, QueryDatasetLineage.NONE)
    internal val SCOPE_PROPERTIES = setOf(TENANT, OWNER, SPACE, TENANTLESS, ACCESS)
    internal val ACCESS_PROPERTIES = setOf(AGGREGATE, ID)
    internal val SENSITIVE_PROPERTIES = setOf(LEVEL, KEEP_PREFIX, KEEP_SUFFIX, REDACT)
    internal val FIELD_PROPERTIES = setOf(
        KIND,
        TYPES,
        NULLABLE,
        ENUM,
        SEMANTIC,
        TITLE,
        DESCRIPTION,
        ALIASES,
        DEPRECATED,
        PROPERTIES,
        ITEMS,
        VALUES,
    )
    internal val ENUM_PROPERTIES = setOf(ENUM_VALUE, ENUM_DESCRIPTION)
}

/** Unions, `null` and unknown values are inferred, never declared. */
private val DECLARABLE_KINDS = listOf(QueryValueKind.SCALAR, QueryValueKind.OBJECT, QueryValueKind.ARRAY)

private val DECLARABLE_TYPES =
    setOf(QueryValueType.STRING, QueryValueType.INTEGER, QueryValueType.DECIMAL, QueryValueType.BOOLEAN)

/** Parses a dataset file ([QueryDatasetProperties]) of [name]; an [IllegalArgumentException] says what is wrong. */
internal fun parseDatasetDocument(name: AggregateType, json: String): QueryDataset {
    val root = try {
        QueryJson.mapper.readTree(json)
    } catch (error: JacksonException) {
        throw IllegalArgumentException("Dataset document is not JSON: ${error.originalMessage}", error)
    }
    require(root is ObjectNode) { "Dataset root must be an object." }
    root.requireOnly(QueryDatasetProperties.ROOT, "dataset")
    val fields = root.get(FIELDS)
    require(fields is ObjectNode) { "Dataset [$FIELDS] must be an object." }
    val scope = root.get(QueryDatasetProperties.SCOPE)
    require(scope is ObjectNode) { "Dataset [${QueryDatasetProperties.SCOPE}] must be an object." }
    scope.requireOnly(QueryDatasetProperties.SCOPE_PROPERTIES, "dataset scope")
    val storage = root.get(QueryDatasetProperties.STORAGE) ?: QueryJson.mapper.createObjectNode()
    require(storage is ObjectNode) { "Dataset [${QueryDatasetProperties.STORAGE}] must be an object." }
    val tenantless = scope.get(QueryDatasetProperties.TENANTLESS)?.let {
        require(it.isBoolean && it.booleanValue()) {
            "Dataset [${QueryDatasetProperties.SCOPE}.${QueryDatasetProperties.TENANTLESS}] must be true when present."
        }
        true
    } ?: false
    val tenant = scope.fieldOf(QueryDatasetProperties.TENANT)
    require((tenant != null) != tenantless) {
        "Dataset [${QueryDatasetProperties.SCOPE}] declares exactly one of " +
            "[${QueryDatasetProperties.TENANT}] (its tenant column) and [${QueryDatasetProperties.TENANTLESS}]."
    }
    val parsedFields = parseDatasetFields(fields)
    val indexes = root.get(INDEXES)?.let(::indexesOf).orEmpty()
    return QueryDataset(
        name = name,
        scope = QueryDatasetScope(
            tenant = tenant,
            tenantless = tenantless,
            owner = scope.fieldOf(QueryDatasetProperties.OWNER),
            space = scope.fieldOf(QueryDatasetProperties.SPACE),
            access = scope.get(QueryDatasetProperties.ACCESS)?.let(::accessOf),
        ),
        declaration = QuerySchemaDeclaration(parsedFields.declarations, indexes),
        identity = root.fieldOf(QueryDatasetProperties.IDENTITY),
        eventTime = root.fieldOf(QueryDatasetProperties.EVENT_TIME),
        title = root.optionalString(TITLE),
        storage = storage,
        lineage = root.get(QueryDatasetProperties.LINEAGE)?.let(::lineageOf) ?: QueryDatasetLineage.SOURCE,
        description = root.optionalString(DESCRIPTION),
        tags = root.get(TAGS)?.let(::tagsOf).orEmpty(),
        metrics = root.get(METRICS)?.let(::metricsOf).orEmpty(),
        fieldGroups = parsedFields.groups,
        exactNumbers = parsedFields.exactNumbers,
    )
}

private data class ParsedDatasetFields(
    val declarations: Map<QueryField<*>, QueryFieldDeclaration>,
    val groups: Map<QueryField<*>, String>,
    val exactNumbers: Map<QueryField<*>, Boolean>,
)

private fun parseDatasetFields(fields: ObjectNode): ParsedDatasetFields {
    val groups = linkedMapOf<QueryField<*>, String>()
    val exactNumbers = linkedMapOf<QueryField<*>, Boolean>()
    val declarations = fields.properties().associate { (field, declaration) ->
        require(declaration is ObjectNode) { "Dataset field [$field] must be an object." }
        val key: QueryField<*> = QueryField(field)
        val stripped = declaration.deepCopy()
        stripped.remove(GROUP)?.let { group ->
            require(group.isString && group.stringValue().isNotBlank()) {
                "Dataset field [$field.$GROUP] must be a non-blank string."
            }
            groups[key] = group.stringValue()
        }
        stripped.remove(EXACT_NUMBER)?.let { exact ->
            require(exact.isBoolean) { "Dataset field [$field.$EXACT_NUMBER] must be a boolean." }
            exactNumbers[key] = exact.booleanValue()
        }
        key to stripped.toDatasetFieldDeclaration(field)
    }
    return ParsedDatasetFields(declarations, groups, exactNumbers)
}

private fun ObjectNode.optionalString(property: String): String? = get(property)?.let {
    require(it.isString) { "Dataset [$property] must be a string." }
    it.stringValue()
}

private fun tagsOf(node: JsonNode): List<String> {
    require(node.isArray) { "Dataset [$TAGS] must be an array of non-blank strings." }
    return node.mapTo(linkedSetOf()) { entry ->
        require(entry.isString && entry.stringValue().isNotBlank()) {
            "Dataset [$TAGS] entries must be non-blank strings."
        }
        entry.stringValue().trim()
    }.toList()
}

private fun metricsOf(node: JsonNode): List<SemanticMetricDescriptor> {
    require(node.isArray) { "Dataset [$METRICS] must be an array of metric objects." }
    return node.mapIndexed { index, entry ->
        val path = "$METRICS[$index]"
        require(entry is ObjectNode) { "Dataset [$path] must be an object." }
        entry.requireOnly(QueryDatasetProperties.METRIC_PROPERTIES, "dataset metric")
        val metricName = entry.get(NAME)?.takeIf(JsonNode::isString)?.stringValue()
        require(!metricName.isNullOrBlank()) { "Dataset [$path.$NAME] must be a non-blank string." }
        val metricNode = entry.get(METRIC)
        require(metricNode is ObjectNode) { "Dataset [$path.$METRIC] must be an aggregation metric object." }
        val aggregationMetric = try {
            QueryJson.mapper.treeToValue(metricNode, AggregationMetric::class.java)
        } catch (error: JacksonException) {
            throw IllegalArgumentException("Dataset [$path.$METRIC] is not a valid aggregation metric.", error)
        }
        val title = entry.get(TITLE)?.let {
            require(it.isString) { "Dataset [$path.$TITLE] must be a string." }
            it.stringValue()
        }
        val description = entry.get(DESCRIPTION)?.let {
            require(it.isString) { "Dataset [$path.$DESCRIPTION] must be a string." }
            it.stringValue()
        }
        val group = entry.get(GROUP)?.let {
            require(
                it.isString && it.stringValue().isNotBlank()
            ) { "Dataset [$path.$GROUP] must be a non-blank string." }
            it.stringValue()
        }
        val semantic = entry.get(SEMANTIC)?.let {
            require(it is ObjectNode) { "Dataset [$path.$SEMANTIC] must be an object." }
            val parsed = QueryJson.mapper.treeToValue(it, QuerySemanticType::class.java)
            require(parsed != QuerySemanticType.Unknown) { "Dataset [$path.$SEMANTIC] has an unknown type." }
            parsed
        }
        SemanticMetricDescriptor(
            name = metricName,
            metric = aggregationMetric,
            title = title,
            description = description,
            semantic = semantic,
            group = group,
        )
    }
}

/** The `lineage` of a dataset file, by its wire name: one of [QueryDatasetProperties.FILE_LINEAGES]. */
private fun lineageOf(lineage: JsonNode): QueryDatasetLineage {
    val named = lineage.takeIf(JsonNode::isString)?.stringValue()?.let { WireNames.entryOf<QueryDatasetLineage>(it) }
    require(named in QueryDatasetProperties.FILE_LINEAGES) {
        "Dataset [${QueryDatasetProperties.LINEAGE}] must be one of " +
            "${QueryDatasetProperties.FILE_LINEAGES.map(WireNames::of)}, not $lineage."
    }
    return checkNotNull(named)
}

/** The `scope.access` of a dataset file: the aggregate whose policy decides its rows, and their aggregate id column. */
private fun accessOf(access: JsonNode): QueryDatasetAccess {
    val path = "${QueryDatasetProperties.SCOPE}.${QueryDatasetProperties.ACCESS}"
    require(access is ObjectNode) { "Dataset [$path] must be an object." }
    access.requireOnly(QueryDatasetProperties.ACCESS_PROPERTIES, "dataset access")
    val aggregate = access.get(QueryDatasetProperties.AGGREGATE)?.takeIf(JsonNode::isString)?.stringValue()
    require(aggregate != null) {
        "Dataset [$path.${QueryDatasetProperties.AGGREGATE}] must name the aggregate, as context.aggregate."
    }
    val id = requireNotNull(access.fieldOf(QueryDatasetProperties.ID)) {
        "Dataset [$path.${QueryDatasetProperties.ID}] must name the column of the aggregate id."
    }
    return QueryDatasetAccess(QueryDataset.nameOf(aggregate), id)
}

private fun ObjectNode.fieldOf(name: String): QueryField<*>? = get(name)?.let {
    require(it.isString) { "Dataset [$name] must name a field." }
    QueryField(it.stringValue())
}

/** A query schema field declaration plus [QueryDatasetProperties.SENSITIVE], which only a dataset may declare. */
private fun ObjectNode.toDatasetFieldDeclaration(field: String): QueryFieldDeclaration {
    val sensitive = get(QueryDatasetProperties.SENSITIVE) ?: return toDeclaration(field)
    val path = "$field.${QueryDatasetProperties.SENSITIVE}"
    require(sensitive is ObjectNode) { "Dataset field [$path] must be an object." }
    sensitive.requireOnly(QueryDatasetProperties.SENSITIVE_PROPERTIES, "dataset sensitivity")
    val level = sensitive.get(QueryDatasetProperties.LEVEL)?.takeIf(JsonNode::isString)?.stringValue()
        ?.let { name -> WireNames.entryOf<SensitivityLevel>(name) }
    require(level != null) {
        "Dataset field [$path.${QueryDatasetProperties.LEVEL}] must be one of " +
            "${WireNames.namesOf<SensitivityLevel>().joinToString()}."
    }
    fun keep(name: String): Int = sensitive.get(name)?.let {
        require(it.isInt && it.intValue() >= 0) { "Dataset field [$path.$name] must be a non-negative integer." }
        it.intValue()
    } ?: 0
    val redact = sensitive.get(QueryDatasetProperties.REDACT)?.let {
        require(it.isBoolean && it.booleanValue()) {
            "Dataset field [$path.${QueryDatasetProperties.REDACT}] must be true when present."
        }
        true
    } ?: false
    val mask = if (redact) {
        require(
            !sensitive.has(QueryDatasetProperties.KEEP_PREFIX) &&
                !sensitive.has(QueryDatasetProperties.KEEP_SUFFIX)
        ) {
            "Dataset field [$path] cannot combine [${QueryDatasetProperties.REDACT}] with " +
                "[${QueryDatasetProperties.KEEP_PREFIX}] or [${QueryDatasetProperties.KEEP_SUFFIX}]."
        }
        QueryMask.REDACT
    } else {
        QueryMask.Keep(
            prefix = keep(QueryDatasetProperties.KEEP_PREFIX),
            suffix = keep(QueryDatasetProperties.KEEP_SUFFIX),
        )
    }
    val rest = deepCopy().apply { remove(QueryDatasetProperties.SENSITIVE) }
    return rest.toDeclaration(field).copy(
        maskRule = DeclarationValue.Set(MaskRule(level, mask)),
    )
}

private fun ObjectNode.toDeclaration(field: String): QueryFieldDeclaration {
    requireOnly(QueryDatasetProperties.FIELD_PROPERTIES, "query schema")
    val enum = enum(field)
    return QueryFieldDeclaration(
        kind = kind(field),
        valueTypes = types(field),
        nullable = boolean(NULLABLE, field),
        enumValues = enum?.let { values -> DeclarationValue.Set(values.map { it.first }) } ?: DeclarationValue.Unset,
        enumDescriptions = enum?.let { values ->
            DeclarationValue.Set(values.mapNotNull { (value, description) -> description?.let { value to it } }.toMap())
        } ?: DeclarationValue.Unset,
        semanticType = semantic(field),
        title = text(TITLE, field),
        description = text(DESCRIPTION, field),
        aliases = aliases(field),
        deprecated = deprecated(field),
        properties = properties(field),
        items = child(ITEMS, field),
        additionalProperties = child(VALUES, field),
    )
}

private fun ObjectNode.kind(field: String): DeclarationValue<QueryValueKind> {
    val value = get(KIND) ?: return DeclarationValue.Unset
    val kind = value.takeIf(JsonNode::isString)?.stringValue()
        ?.let { name -> DECLARABLE_KINDS.firstOrNull { WireNames.of(it) == name } }
    require(kind != null) {
        "Query schema [$field.$KIND] must be one of ${DECLARABLE_KINDS.joinToString { WireNames.of(it) }}."
    }
    return DeclarationValue.Set(kind)
}

private fun ObjectNode.types(field: String): DeclarationValue<Set<QueryValueType>> {
    val value = get(TYPES) ?: return DeclarationValue.Unset
    require(value.isArray && !value.isEmpty) { "Query schema [$field.$TYPES] must be a non-empty array." }
    return DeclarationValue.Set(
        value.asSequence().map { item ->
            val type = item.takeIf(JsonNode::isString)?.stringValue()?.let { name ->
                DECLARABLE_TYPES.firstOrNull { it.value == name }
            }
            require(type != null) { "Query schema [$field.$TYPES] values must be one of $DECLARABLE_TYPES." }
            type
        }.toSet(),
    )
}

private fun ObjectNode.boolean(name: String, field: String): DeclarationValue<Boolean> {
    val value = get(name) ?: return DeclarationValue.Unset
    require(value.isBoolean) { "Query schema [$field.$name] must be a boolean." }
    return DeclarationValue.Set(value.booleanValue())
}

private fun ObjectNode.text(name: String, field: String): DeclarationValue<String?> {
    val value = get(name) ?: return DeclarationValue.Unset
    require(value.isString) { "Query schema [$field.$name] must be a string." }
    return DeclarationValue.Set(value.stringValue())
}

private fun ObjectNode.aliases(field: String): DeclarationValue<Set<QueryField<*>>> {
    val value = get(ALIASES) ?: return DeclarationValue.Unset
    require(value.isArray && !value.isEmpty) { "Query schema [$field.$ALIASES] must be a non-empty array." }
    val parsed = linkedSetOf<QueryField<*>>()
    value.forEach { entry ->
        require(entry.isString && entry.stringValue().isNotBlank()) {
            "Query schema [$field.$ALIASES] entries must be non-blank strings."
        }
        val alias = QueryField(entry.stringValue())
        require(parsed.add(alias)) { "Query schema [$field.$ALIASES] repeats alias [$alias]." }
    }
    return DeclarationValue.Set(parsed)
}

private fun ObjectNode.deprecated(field: String): DeclarationValue<QueryDeprecation?> {
    val value = get(DEPRECATED) ?: return DeclarationValue.Unset
    if (value.isBoolean) {
        require(value.booleanValue()) { "Query schema [$field.$DEPRECATED] must be true or an object when present." }
        return DeclarationValue.Set(QueryDeprecation())
    }
    require(value is ObjectNode) { "Query schema [$field.$DEPRECATED] must be true or an object when present." }
    value.requireOnly(QueryDatasetProperties.DEPRECATED_PROPERTIES, "query schema deprecation")
    val message = value.get(MESSAGE)?.let {
        require(it.isString && it.stringValue().isNotBlank()) {
            "Query schema [$field.$DEPRECATED.$MESSAGE] must be a non-blank string."
        }
        it.stringValue()
    }
    return DeclarationValue.Set(QueryDeprecation(message))
}

private fun indexesOf(node: JsonNode): List<QueryIndexDeclaration> {
    require(node.isArray) { "Dataset [$INDEXES] must be an array of index objects." }
    return node.mapIndexed { index, entry ->
        val path = "$INDEXES[$index]"
        require(entry is ObjectNode) { "Dataset [$path] must be an object." }
        entry.requireOnly(QueryDatasetProperties.INDEX_PROPERTIES, "dataset index")
        val indexName = entry.get(NAME)?.takeIf(JsonNode::isString)?.stringValue()
        require(!indexName.isNullOrBlank()) { "Dataset [$path.$NAME] must be a non-blank string." }
        val keysNode = entry.get(KEYS)
        require(keysNode != null && keysNode.isArray && !keysNode.isEmpty) {
            "Dataset [$path.$KEYS] must be a non-empty array of field names."
        }
        val keys = keysNode.toList().map { key ->
            require(key.isString && key.stringValue().isNotBlank()) {
                "Dataset [$path.$KEYS] entries must be non-blank strings."
            }
            key.stringValue()
        }
        val descending = entry.get(DESCENDING)?.let { descNode ->
            require(descNode.isArray) { "Dataset [$path.$DESCENDING] must be an array of field names." }
            val unique = linkedSetOf<String>()
            descNode.forEach { key ->
                require(key.isString && key.stringValue().isNotBlank()) {
                    "Dataset [$path.$DESCENDING] entries must be non-blank strings."
                }
                require(
                    unique.add(key.stringValue())
                ) { "Dataset [$path.$DESCENDING] repeats key [${key.stringValue()}]." }
            }
            unique
        }.orEmpty()
        QueryIndexDeclaration(indexName, keys, descending)
    }
}

/** The declared values, each with its description; `null` when the field declares no enum. */
private fun ObjectNode.enum(field: String): List<Pair<JsonNode, String?>>? {
    val value = get(ENUM) ?: return null
    require(value.isArray && !value.isEmpty) { "Query schema [$field.$ENUM] must be a non-empty array." }
    val values = value.toList().map { entry ->
        require(entry is ObjectNode && entry.has(ENUM_VALUE)) {
            "Query schema [$field.$ENUM] entries must be objects with a [$ENUM_VALUE]."
        }
        entry.requireOnly(QueryDatasetProperties.ENUM_PROPERTIES, "query schema")
        val description = entry.get(ENUM_DESCRIPTION)
        require(description == null || description.isString) {
            "Query schema [$field.$ENUM.$ENUM_DESCRIPTION] must be a string."
        }
        entry.get(ENUM_VALUE) to description?.stringValue()
    }
    require(values.map { it.first }.distinct().size == values.size) { "Query schema [$field.$ENUM] repeats a value." }
    return values
}

private fun ObjectNode.semantic(field: String): DeclarationValue<QuerySemanticType?> {
    val value = get(SEMANTIC) ?: return DeclarationValue.Unset
    require(value is ObjectNode) { "Query schema [$field.$SEMANTIC] must be an object." }
    val semantic = QueryJson.mapper.treeToValue(value, QuerySemanticType::class.java)
    require(semantic != QuerySemanticType.Unknown) { "Query schema [$field.$SEMANTIC] has an unknown type." }
    return DeclarationValue.Set(semantic)
}

private fun ObjectNode.properties(field: String): DeclarationValue<Map<String, QueryFieldDeclaration>> {
    val value = get(PROPERTIES) ?: return DeclarationValue.Unset
    require(value is ObjectNode) { "Query schema [$field.$PROPERTIES] must be an object." }
    return DeclarationValue.Set(
        value.properties().associate { (name, node) ->
            requireQueryPathSegment(name)
            require(node is ObjectNode) { "Query schema [$field.$PROPERTIES.$name] must be an object." }
            name to node.toDeclaration("$field.$name")
        },
    )
}

private fun ObjectNode.child(name: String, field: String): DeclarationValue<QueryFieldDeclaration?> {
    val value = get(name) ?: return DeclarationValue.Unset
    require(value is ObjectNode) { "Query schema [$field.$name] must be an object." }
    return DeclarationValue.Set(value.toDeclaration("$field.$name"))
}

private fun ObjectNode.requireOnly(allowed: Set<String>, subject: String) {
    val unknown = properties().map { it.key }.filterNot(allowed::contains)
    require(unknown.isEmpty()) { "Unknown $subject properties: $unknown." }
}
