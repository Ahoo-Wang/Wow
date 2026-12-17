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

package me.ahoo.wow.test.query

import kotlinx.coroutines.runBlocking
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.query.FilterOperator
import me.ahoo.wow.api.query.QueryValueKind
import me.ahoo.wow.api.query.annotation.SensitivityLevel
import me.ahoo.wow.kernel.AggregateModel
import me.ahoo.wow.manifest.Manifest
import me.ahoo.wow.query.QueryCaller
import me.ahoo.wow.query.QueryEntry
import me.ahoo.wow.query.descriptor.FieldDescriptor
import me.ahoo.wow.query.engine.QueryEngine
import me.ahoo.wow.query.memory.InMemoryQueryStorage
import me.ahoo.wow.query.schema.QuerySemanticType
import me.ahoo.wow.query.schema.QueryValueType

/**
 * A compiled snapshot query field descriptor for schema, temporal (`@QueryTemporal`), title, and capability contract
 * audits in tests without opting in to internal query-engine APIs.
 *
 * Fields may be added in later releases; construct instances through [snapshotFieldsOf] or [snapshotFieldOf].
 */
class SnapshotFieldDescriptor internal constructor(
    val path: String,
    val types: Set<QueryValueType>,
    val kind: QueryValueKind,
    val nullable: Boolean,
    val semantic: QuerySemanticType? = null,
    val title: String? = null,
    val description: String? = null,
    val scope: String? = null,
    val role: String? = null,
    val filterOperators: List<FilterOperator> = emptyList(),
    val sortable: Boolean = false,
    val cursorSortable: Boolean = false,
    val aggregatable: Boolean = false,
    val groupable: Boolean = false,
    val sensitivity: SensitivityLevel? = null,
    val deprecated: Boolean = false,
    val deprecationMessage: String? = null,
    val aliases: List<String> = emptyList(),
    val exactNumber: Boolean? = null,
    val group: String? = null,
) {
    override fun equals(other: Any?): Boolean =
        this === other || other is SnapshotFieldDescriptor && valueFields() == other.valueFields()

    override fun hashCode(): Int = valueFields().hashCode()

    override fun toString(): String =
        "SnapshotFieldDescriptor(path=$path, types=$types, kind=$kind, nullable=$nullable, semantic=$semantic, " +
            "title=$title, scope=$scope, role=$role)"

    private fun valueFields(): List<Any?> = listOf(
        path,
        types,
        kind,
        nullable,
        semantic,
        title,
        description,
        scope,
        role,
        filterOperators,
        sortable,
        cursorSortable,
        aggregatable,
        groupable,
        sensitivity,
        deprecated,
        deprecationMessage,
        aliases,
        exactNumber,
        group,
    )
}

/**
 * Compiles the snapshot query model of [type] from the Manifest fragments on [classLoader]'s class path (against the
 * in-memory reference query storage) and returns all compiled [SnapshotFieldDescriptor]s.
 */
fun snapshotFieldsOf(
    type: AggregateType,
    classLoader: ClassLoader = defaultTestClassLoader(),
): List<SnapshotFieldDescriptor> = snapshotFieldsOf(serviceManifest(classLoader = classLoader), type)

/**
 * Compiles the snapshot query model of [aggregate] in [context] from [classLoader]'s class path and returns all
 * compiled [SnapshotFieldDescriptor]s.
 */
fun snapshotFieldsOf(
    context: String,
    aggregate: String,
    classLoader: ClassLoader = defaultTestClassLoader(),
): List<SnapshotFieldDescriptor> = snapshotFieldsOf(AggregateType(context, aggregate), classLoader)

/**
 * Compiles the snapshot query model of [model]'s aggregate from [classLoader]'s class path and returns all compiled
 * [SnapshotFieldDescriptor]s.
 */
fun snapshotFieldsOf(
    model: AggregateModel<*>,
    classLoader: ClassLoader = defaultTestClassLoader(),
): List<SnapshotFieldDescriptor> = snapshotFieldsOf(model.type, classLoader)

/**
 * Compiles the snapshot query model of [type] from [manifest] (against the in-memory reference query storage) and
 * returns all compiled [SnapshotFieldDescriptor]s.
 */
fun snapshotFieldsOf(
    manifest: Manifest,
    type: AggregateType,
): List<SnapshotFieldDescriptor> {
    val aggregate = manifest.aggregateOf(type) ?: throw IllegalStateException(
        missingSnapshotAggregateMessage(manifest, type),
    )
    check(aggregate.snapshot.enabled) {
        "Aggregate $type does not enable snapshots in the Manifest."
    }
    val engine = QueryEngine.Builder(manifest)
        .snapshots(InMemoryQueryStorage()) { it == type }
        .refuseMissingAccessPoliciesAtRead("Snapshot descriptor inspection requires no access policy.")
        .build()
    val gateway = checkNotNull(engine.snapshots(type)) {
        "Snapshot query model for $type is not available."
    }
    val descriptor = runBlocking {
        gateway.describe(QueryEntry.IN_PROCESS, QueryCaller.IN_PROCESS)
    }
    return descriptor.fields.map(::toSnapshotFieldDescriptor)
}

/**
 * Returns the compiled [SnapshotFieldDescriptor] of [path] on [type]'s snapshot query model from [classLoader]'s class
 * path, or `null` when no field has that logical path.
 */
fun snapshotFieldOf(
    type: AggregateType,
    path: String,
    classLoader: ClassLoader = defaultTestClassLoader(),
): SnapshotFieldDescriptor? = snapshotFieldsOf(type, classLoader).firstOrNull { it.path == path }

/**
 * Returns the compiled [SnapshotFieldDescriptor] of [path] on [type]'s snapshot query model from [manifest], or `null`
 * when no field has that logical path.
 */
fun snapshotFieldOf(
    manifest: Manifest,
    type: AggregateType,
    path: String,
): SnapshotFieldDescriptor? = snapshotFieldsOf(manifest, type).firstOrNull { it.path == path }

private fun toSnapshotFieldDescriptor(field: FieldDescriptor): SnapshotFieldDescriptor = SnapshotFieldDescriptor(
    path = field.path,
    types = field.types,
    kind = field.kind,
    nullable = field.nullable,
    semantic = field.semantic,
    title = field.title,
    description = field.description,
    scope = field.scope,
    role = field.role,
    filterOperators = field.filter.operators,
    sortable = field.sort.paged,
    cursorSortable = field.sort.cursor,
    aggregatable = field.aggregate != null,
    groupable = field.aggregate?.groups?.isNotEmpty() == true,
    sensitivity = field.sensitivity?.level,
    deprecated = field.deprecated != null,
    deprecationMessage = field.deprecated?.message,
    aliases = field.aliases,
    exactNumber = field.exactNumber,
    group = field.group,
)

private fun missingSnapshotAggregateMessage(manifest: Manifest, type: AggregateType): String {
    val discovered = manifest.contexts.flatMap { context ->
        context.aggregates.map { aggregate -> AggregateType(context.name, aggregate.name).toString() }
    }.sorted()
    if (discovered.isEmpty()) {
        return "Manifest defines no aggregates while inspecting snapshot fields of $type."
    }
    return "Aggregate $type was not found in the Manifest. Found: ${discovered.joinToString()}."
}
