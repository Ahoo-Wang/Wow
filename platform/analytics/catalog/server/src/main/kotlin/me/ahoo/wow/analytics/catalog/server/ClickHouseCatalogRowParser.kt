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
import tools.jackson.databind.JsonNode
import tools.jackson.databind.json.JsonMapper

/** Decodes `wow_catalog` JSONEachRow rows into [CatalogRow], including `sensitive` masks and `path_types`. */
internal object ClickHouseCatalogRowParser {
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
        pathTypes = pathTypesOf(row.text("path_types"), json),
    )

    private fun JsonNode.text(name: String): String = get(name)?.asString().orEmpty()

    private fun pathTypesOf(raw: String, json: JsonMapper): List<SourcePathType> {
        if (raw.isBlank()) return emptyList()
        val tree = runCatching { json.readTree(raw) }.getOrNull() ?: return emptyList()
        if (!tree.isArray) return emptyList()
        return tree.values().mapNotNull { entry ->
            val path = entry.text("path")
            val kind = entry.text("kind")
            if (path.isEmpty() || kind.isEmpty()) {
                null
            } else {
                SourcePathType(
                    path = path,
                    kind = kind,
                    valueType = entry["valueType"]?.takeUnless { it.isNull }?.asString()?.takeIf { it.isNotEmpty() },
                    format = entry["format"]?.takeUnless { it.isNull }?.asString()?.takeIf { it.isNotEmpty() },
                    arrayDepth = entry["arrayDepth"]?.asInt() ?: 0,
                )
            }
        }
    }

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
