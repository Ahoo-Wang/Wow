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

package me.ahoo.wow.analytics.catalog.server

import me.ahoo.wow.analytics.catalog.api.source.FieldSensitivity
import me.ahoo.wow.analytics.catalog.api.source.SourceAccessAttribute
import me.ahoo.wow.analytics.catalog.api.source.SourceColumn
import me.ahoo.wow.analytics.catalog.api.source.SourcePathType
import me.ahoo.wow.analytics.catalog.api.source.SourceReference
import me.ahoo.wow.analytics.catalog.domain.warehouse.CatalogRow
import tools.jackson.core.JacksonException
import tools.jackson.databind.DeserializationFeature
import tools.jackson.databind.JsonNode
import tools.jackson.databind.json.JsonMapper

/** Decodes `wow_catalog` JSONEachRow rows into [CatalogRow], including `sensitive` masks and `path_types`. */
internal object ClickHouseCatalogRowParser {
    private const val CATALOG_TABLE = "wow_catalog"
    private const val PATH_TYPES_COLUMN = "path_types"

    private class ParsedPathTypes(val pathTypes: List<SourcePathType>, val problem: String? = null)

    fun parse(row: JsonNode, json: JsonMapper): CatalogRow = CatalogRow(
        database = row.text("database"),
        table = row.text("table"),
        tableUuid = row.text("table_uuid"),
        role = row.text("role"),
        service = row.text("service"),
        context = row.text("context"),
        aggregate = row.text("aggregate"),
        ownership = row.text("ownership"),
        tenantColumn = row.text("tenant_column"),
        ownerColumn = row.text("owner_column"),
        spaceColumn = row.text("space_column"),
        sensitive = row["sensitive"]?.values()?.map { sensitivityOf(it, json) }.orEmpty(),
        references = row["references"]?.values()?.map {
            SourceReference(it.text("path"), it.text("context"), it.text("aggregate"))
        }.orEmpty(),
        eventRevisions = row["event_revisions"]?.properties()?.associate { (name, revision) ->
            name to revision.asString().toInt()
        }.orEmpty(),
        fingerprint = row.text("fingerprint"),
        columnsHash = row.text("columns_hash"),
        columns = row["columns"]?.values()?.map {
            SourceColumn(it.text("name"), it.text("type"))
        }.orEmpty(),
        writtenAt = row.text("written_at"),
        writer = row.text("writer"),
        access = row.text("access"),
        declaredPaths = row.required("declared_paths").values().map { it.asString() },
        accessAttributes = row["access_attributes"]?.values()?.map {
            SourceAccessAttribute(
                name = it.text("name"),
                type = it.text("type"),
                multiple = it["multiple"]?.booleanValue() == true,
            )
        }.orEmpty(),
        accessPolicyMode = row.text("access_policy_mode"),
        accessPolicyDigest = row.text("access_policy_digest"),
        accessPolicyRule = row.text("access_policy_rule"),
        pathTypes = emptyList(),
    ).let { parsed ->
        val pathTypes = parsePathTypes(row, json)
        parsed.copy(pathTypes = pathTypes.pathTypes, pathTypesProblem = pathTypes.problem)
    }

    private fun JsonNode.text(name: String): String = get(name)?.asString().orEmpty()

    private fun parsePathTypes(row: JsonNode, json: JsonMapper): ParsedPathTypes = try {
        ParsedPathTypes(pathTypesOf(row, json))
    } catch (invalid: IllegalStateException) {
        ParsedPathTypes(emptyList(), invalid.message)
    }

    private fun pathTypesOf(row: JsonNode, json: JsonMapper): List<SourcePathType> {
        val column = row[PATH_TYPES_COLUMN]
        if (column == null || column.isNull) return emptyList()
        val database = row.text("database")
        val table = row.text("table")
        val writer = row.text("writer")
        check(column.isString) { invalidPathTypes(database, table, writer, "must be a JSON string") }
        val raw = column.stringValue()
        if (raw.isBlank()) return emptyList()
        val tree = try {
            json.reader().with(DeserializationFeature.FAIL_ON_TRAILING_TOKENS).readTree(raw)
        } catch (_: JacksonException) {
            throw IllegalStateException(invalidPathTypes(database, table, writer, "is not valid JSON"))
        }
        check(tree.isArray) { invalidPathTypes(database, table, writer, "must be a JSON array") }
        return tree.values().mapIndexed { index, entry ->
            parsePathTypeEntry(entry, index, database, table, writer)
        }
    }

    private fun parsePathTypeEntry(
        entry: JsonNode,
        index: Int,
        database: String,
        table: String,
        writer: String,
    ): SourcePathType {
        check(entry.isObject) { invalidPathTypes(database, table, writer, "entry [$index] must be a JSON object") }
        val path = checkNotNull(entry.requiredString("path")) {
            invalidPathTypes(database, table, writer, "entry [$index] must have a non-empty string 'path'")
        }
        val kind = checkNotNull(entry.requiredString("kind")) {
            invalidPathTypes(database, table, writer, "entry [$index] must have a non-empty string 'kind'")
        }
        return SourcePathType(
            path = path,
            kind = kind,
            valueType = entry.optionalString("valueType", index, database, table, writer),
            format = entry.optionalString("format", index, database, table, writer),
            arrayDepth = entry.optionalArrayDepth(index, database, table, writer),
        )
    }

    private fun JsonNode.requiredString(field: String): String? =
        get(field)?.takeIf { it.isString }?.stringValue()?.takeIf { it.isNotEmpty() }

    private fun JsonNode.optionalString(
        field: String,
        index: Int,
        database: String,
        table: String,
        writer: String,
    ): String? {
        val node = get(field) ?: return null
        if (node.isNull) return null
        check(node.isString) {
            invalidPathTypes(database, table, writer, "entry [$index] field '$field' must be a string or null")
        }
        return node.stringValue().takeIf { it.isNotEmpty() }
    }

    private fun JsonNode.optionalArrayDepth(
        index: Int,
        database: String,
        table: String,
        writer: String,
    ): Int {
        val node = get("arrayDepth") ?: return 0
        check(node.isIntegralNumber && node.canConvertToInt() && node.intValue() >= 0) {
            invalidPathTypes(
                database,
                table,
                writer,
                "entry [$index] field 'arrayDepth' must be a non-negative integer",
            )
        }
        return node.intValue()
    }

    private fun invalidPathTypes(database: String, table: String, writer: String, reason: String): String =
        "Invalid $CATALOG_TABLE column [$PATH_TYPES_COLUMN] for [$database.$table] written by [$writer]: $reason."

    private fun sensitivityOf(entry: JsonNode, json: JsonMapper): FieldSensitivity {
        val mask = entry.text("mask").takeIf { it.isNotBlank() }?.let(json::readTree)
        return FieldSensitivity(
            path = entry.text("path"),
            level = ClickHouseWarehouseCatalog.levelOf(entry.text("path"), entry.text("level")),
            keepPrefix = mask?.get("keepPrefix")?.asInt() ?: 0,
            keepSuffix = mask?.get("keepSuffix")?.asInt() ?: 0,
            strategy = mask?.get("strategy")?.asString(),
            event = entry.text("event"),
            revision = entry["revision"]?.asString()?.toIntOrNull() ?: 0,
        )
    }
}
