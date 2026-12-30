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
import me.ahoo.wow.analytics.catalog.domain.warehouse.CatalogTrust
import me.ahoo.wow.api.query.annotation.SensitivityLevel
import tools.jackson.core.JacksonException
import tools.jackson.databind.DeserializationFeature
import tools.jackson.databind.JsonNode
import tools.jackson.databind.json.JsonMapper

/**
 * Decodes `wow_catalog` JSONEachRow rows into [CatalogRow], capturing malformed JSON or unexpected column shapes on
 * [CatalogRow.parseProblems] so one corrupt row never aborts table sync or hides sibling policy claims.
 */
internal object ClickHouseCatalogRowParser {
    private const val CATALOG_TABLE = "wow_catalog"
    private const val SENSITIVE_COLUMN = "sensitive"
    private const val REFERENCES_COLUMN = "references"
    private const val EVENT_REVISIONS_COLUMN = "event_revisions"
    private const val COLUMNS_COLUMN = "columns"
    private const val DECLARED_PATHS_COLUMN = "declared_paths"
    private const val ACCESS_ATTRIBUTES_COLUMN = "access_attributes"
    private const val PATH_TYPES_COLUMN = "path_types"
    private const val FORMAT_COLUMN = "format"

    private data class ParsedMask(
        val keepPrefix: Int = 0,
        val keepSuffix: Int = 0,
        val strategy: String? = null,
        val redact: Boolean = false,
    ) {
        companion object {
            val FULL = ParsedMask()
        }
    }

    fun parse(row: JsonNode, json: JsonMapper): CatalogRow {
        if (!row.isObject) {
            return invalidRootRow()
        }
        return RowDecoder(row, json).decode()
    }

    private fun invalidRootRow(): CatalogRow = CatalogRow(
        database = "",
        table = "",
        tableUuid = "",
        role = "",
        service = "",
        context = "",
        aggregate = "",
        ownership = "",
        tenantColumn = "",
        ownerColumn = "",
        spaceColumn = "",
        sensitive = emptyList(),
        references = emptyList(),
        eventRevisions = emptyMap(),
        fingerprint = "",
        writtenAt = "",
        writer = "",
        parseProblems = listOf("Invalid $CATALOG_TABLE row: must be a JSON object."),
    )

    private class RowDecoder(
        private val row: JsonNode,
        private val json: JsonMapper,
    ) {
        private val problems = mutableListOf<String>()
        private val database = stringOrEmpty(row["database"])
        private val table = stringOrEmpty(row["table"])
        private val writer = stringOrEmpty(row["writer"])

        fun decode(): CatalogRow {
            validateHeaderString("database")
            validateHeaderString("table")
            val tableUuid = text("table_uuid")
            val role = text("role")
            val service = text("service")
            val context = text("context")
            val aggregate = text("aggregate")
            val ownership = text("ownership")
            val tenantColumn = text("tenant_column")
            val ownerColumn = text("owner_column")
            val spaceColumn = text("space_column")
            val sensitive = parseSensitive()
            val references = parseReferences()
            val eventRevisions = parseEventRevisions()
            val fingerprint = text("fingerprint")
            val columnsHash = text("columns_hash")
            val columns = parseColumns()
            val writtenAt = text("written_at")
            validateHeaderString("writer")
            val access = text("access")
            val declaredPaths = parseDeclaredPaths()
            val accessAttributes = parseAccessAttributes()
            val accessPolicyMode = text("access_policy_mode")
            val accessPolicyDigest = text("access_policy_digest")
            val accessPolicyRule = text("access_policy_rule")
            val pathTypes = parsePathTypes()
            val format = parseFormat()
            return CatalogRow(
                database = database,
                table = table,
                tableUuid = tableUuid,
                role = role,
                service = service,
                context = context,
                aggregate = aggregate,
                ownership = ownership,
                tenantColumn = tenantColumn,
                ownerColumn = ownerColumn,
                spaceColumn = spaceColumn,
                sensitive = sensitive,
                references = references,
                eventRevisions = eventRevisions,
                fingerprint = fingerprint,
                columnsHash = columnsHash,
                columns = columns,
                writtenAt = writtenAt,
                writer = writer,
                access = access,
                declaredPaths = declaredPaths,
                accessAttributes = accessAttributes,
                accessPolicyMode = accessPolicyMode,
                accessPolicyDigest = accessPolicyDigest,
                accessPolicyRule = accessPolicyRule,
                pathTypes = pathTypes,
                parseProblems = problems.toList(),
                format = format,
            )
        }

        /** The row's format; [CatalogTrust.UNREADABLE_FORMAT] when it has none or no integer, whose text is never told. */
        private fun parseFormat(): Int {
            val node = row[FORMAT_COLUMN]
            val format = node?.nonNegativeInt()
            when {
                node == null -> record(FORMAT_COLUMN, "is missing")
                format == null -> record(FORMAT_COLUMN, "must be a JSON integer")
                format != CatalogTrust.SUPPORTED_FORMAT ->
                    record(FORMAT_COLUMN, "is the unsupported format $format, not ${CatalogTrust.SUPPORTED_FORMAT}")
            }
            return format ?: CatalogTrust.UNREADABLE_FORMAT
        }

        private fun validateHeaderString(name: String) {
            val node = row[name] ?: return
            if (!node.isNull && !node.isString) {
                record(name, "must be a JSON string")
            }
        }

        private fun text(name: String): String {
            val node = row[name] ?: return ""
            if (node.isNull) return ""
            if (!node.isString) {
                record(name, "must be a JSON string")
                return ""
            }
            return node.stringValue()
        }

        private fun parseSensitive(): List<FieldSensitivity> {
            val column = row[SENSITIVE_COLUMN] ?: return emptyList()
            if (!column.isArray) {
                record(SENSITIVE_COLUMN, "must be a JSON array")
                return emptyList()
            }
            return column.values().mapIndexedNotNull { index, entry ->
                parseSensitivityEntry(entry, index)
            }
        }

        private fun parseSensitivityEntry(entry: JsonNode, index: Int): FieldSensitivity? {
            if (!entry.isObject) {
                record(SENSITIVE_COLUMN, "entry [$index] must be a JSON object")
                return null
            }
            val path = entry.requiredString("path")
            if (path == null) {
                record(SENSITIVE_COLUMN, "entry [$index] must have a non-empty string 'path'")
                return null
            }
            val rawLevel = entry.requiredString("level")
            val level = if (rawLevel == null) {
                record(SENSITIVE_COLUMN, "entry [$index] must have a non-empty string 'level'")
                SensitivityLevel.CONFIDENTIAL
            } else {
                ClickHouseWarehouseCatalog.levelOf(rawLevel, "$database.$table/$writer")
            }
            val mask = parseMask(entry["mask"], index)
            val event = parseSensitivityEvent(entry["event"], index)
            val revision = parseSensitivityRevision(entry["revision"], index)
            return FieldSensitivity(
                path = path,
                level = level,
                keepPrefix = mask.keepPrefix,
                keepSuffix = mask.keepSuffix,
                strategy = mask.strategy,
                event = event,
                revision = revision,
                redact = mask.redact,
            )
        }

        private fun parseMask(node: JsonNode?, index: Int): ParsedMask {
            if (node == null || node.isNull) return ParsedMask.FULL
            if (!node.isString) {
                record(SENSITIVE_COLUMN, "entry [$index] field 'mask' must be a JSON string")
                return ParsedMask.FULL
            }
            val raw = node.stringValue()
            if (raw.isBlank()) return ParsedMask.FULL
            val tree = try {
                json.reader().with(DeserializationFeature.FAIL_ON_TRAILING_TOKENS).readTree(raw)
            } catch (_: JacksonException) {
                record(SENSITIVE_COLUMN, "entry [$index] field 'mask' is not valid JSON")
                return ParsedMask.FULL
            }
            if (!tree.isObject) {
                record(SENSITIVE_COLUMN, "entry [$index] field 'mask' must be a JSON object")
                return ParsedMask.FULL
            }
            return parseMaskObject(tree, index)
        }

        private fun parseMaskObject(tree: JsonNode, index: Int): ParsedMask {
            val redact = tree["redact"]?.takeUnless { it.isNull }
            val strategy = tree["strategy"]?.takeUnless { it.isNull }
            val prefix = tree["keepPrefix"]?.takeUnless { it.isNull }
            val suffix = tree["keepSuffix"]?.takeUnless { it.isNull }
            if (redact != null) {
                return parseRedactMask(redact, strategy, prefix, suffix, index)
            }
            if (strategy != null) {
                return parseStrategyMask(strategy, prefix, suffix, index)
            }
            val keepPrefix = parseMaskCount(prefix, "keepPrefix", index) ?: return ParsedMask.FULL
            val keepSuffix = parseMaskCount(suffix, "keepSuffix", index) ?: return ParsedMask.FULL
            return ParsedMask(keepPrefix = keepPrefix, keepSuffix = keepSuffix)
        }

        private fun parseRedactMask(
            redact: JsonNode,
            strategy: JsonNode?,
            prefix: JsonNode?,
            suffix: JsonNode?,
            index: Int,
        ): ParsedMask {
            if (!redact.isBoolean || !redact.booleanValue()) {
                record(SENSITIVE_COLUMN, "entry [$index] mask field 'redact' must be true when present")
            } else if (strategy != null || prefix != null || suffix != null) {
                record(
                    SENSITIVE_COLUMN,
                    "entry [$index] mask field 'redact' cannot be combined with 'strategy', 'keepPrefix', or 'keepSuffix'",
                )
            }
            return ParsedMask(redact = true)
        }

        private fun parseStrategyMask(
            strategy: JsonNode,
            prefix: JsonNode?,
            suffix: JsonNode?,
            index: Int,
        ): ParsedMask {
            if (!strategy.isString || strategy.stringValue().isBlank()) {
                record(SENSITIVE_COLUMN, "entry [$index] mask field 'strategy' must be a non-empty string or null")
                return ParsedMask.FULL
            }
            if (prefix != null || suffix != null) {
                record(
                    SENSITIVE_COLUMN,
                    "entry [$index] mask field 'strategy' cannot be combined with 'keepPrefix' or 'keepSuffix'",
                )
                return ParsedMask.FULL
            }
            return ParsedMask(strategy = strategy.stringValue())
        }

        private fun parseMaskCount(node: JsonNode?, field: String, index: Int): Int? {
            if (node == null) return 0
            val count = node.nonNegativeInt()
            if (count == null) {
                record(SENSITIVE_COLUMN, "entry [$index] mask field '$field' must be a non-negative integer")
                return null
            }
            return count
        }

        private fun parseSensitivityEvent(node: JsonNode?, index: Int): String {
            if (node == null || node.isNull) return ""
            if (!node.isString) {
                record(SENSITIVE_COLUMN, "entry [$index] field 'event' must be a string")
                return ""
            }
            return node.stringValue()
        }

        private fun parseSensitivityRevision(node: JsonNode?, index: Int): Int {
            if (node == null || node.isNull) return 0
            val revision = node.nonNegativeInt(allowNumericString = true)
            if (revision == null) {
                record(SENSITIVE_COLUMN, "entry [$index] field 'revision' must be a non-negative integer")
                return 0
            }
            return revision
        }

        private fun parseReferences(): List<SourceReference> {
            val column = row[REFERENCES_COLUMN] ?: return emptyList()
            if (!column.isArray) {
                record(REFERENCES_COLUMN, "must be a JSON array")
                return emptyList()
            }
            val parsed = mutableListOf<SourceReference>()
            column.values().forEachIndexed { index, entry ->
                val ref = parseReferenceEntry(entry, index) ?: return emptyList()
                parsed += ref
            }
            return parsed
        }

        private fun parseReferenceEntry(entry: JsonNode, index: Int): SourceReference? {
            if (!entry.isObject) {
                record(REFERENCES_COLUMN, "entry [$index] must be a JSON object")
                return null
            }
            val path = entry.requiredString("path")
            if (path == null) {
                record(REFERENCES_COLUMN, "entry [$index] must have a non-empty string 'path'")
                return null
            }
            val contextNode = entry["context"]
            val context = when {
                contextNode == null || contextNode.isNull -> ""
                contextNode.isString -> contextNode.stringValue()
                else -> {
                    record(REFERENCES_COLUMN, "entry [$index] field 'context' must be a string")
                    return null
                }
            }
            val aggregate = entry.requiredString("aggregate")
            if (aggregate == null) {
                record(REFERENCES_COLUMN, "entry [$index] must have a non-empty string 'aggregate'")
                return null
            }
            return SourceReference(path, context, aggregate)
        }

        private fun parseEventRevisions(): Map<String, Int> {
            val column = row[EVENT_REVISIONS_COLUMN] ?: return emptyMap()
            return when {
                column.isArray -> parseEventRevisionPairs(column)
                column.isObject -> parseEventRevisionObject(column)
                else -> {
                    record(EVENT_REVISIONS_COLUMN, "must be a JSON object or array of [name, revision] pairs")
                    emptyMap()
                }
            }
        }

        private fun parseEventRevisionPairs(column: JsonNode): Map<String, Int> {
            val parsed = linkedMapOf<String, Int>()
            column.values().forEachIndexed { index, entry ->
                if (!entry.isArray || entry.size() != 2) {
                    record(EVENT_REVISIONS_COLUMN, "entry [$index] must be a [name, revision] pair")
                    return emptyMap()
                }
                val nameNode = entry[0]
                if (!nameNode.isString) {
                    record(EVENT_REVISIONS_COLUMN, "entry [$index] must have a string name")
                    return emptyMap()
                }
                val revision = entry[1].nonNegativeInt(allowNumericString = true)
                if (revision == null) {
                    record(EVENT_REVISIONS_COLUMN, "entry [$index] must have a non-negative integer revision")
                    return emptyMap()
                }
                parsed[nameNode.stringValue()] = revision
            }
            return parsed
        }

        private fun parseEventRevisionObject(column: JsonNode): Map<String, Int> {
            val parsed = linkedMapOf<String, Int>()
            column.properties().forEachIndexed { index, (name, value) ->
                val revision = value.nonNegativeInt(allowNumericString = true)
                if (revision == null) {
                    record(EVENT_REVISIONS_COLUMN, "entry [$index] must be a non-negative integer")
                    return emptyMap()
                }
                parsed[name] = revision
            }
            return parsed
        }

        private fun parseColumns(): List<SourceColumn> {
            val column = row[COLUMNS_COLUMN] ?: return emptyList()
            if (!column.isArray) {
                record(COLUMNS_COLUMN, "must be a JSON array")
                return emptyList()
            }
            val parsed = mutableListOf<SourceColumn>()
            column.values().forEachIndexed { index, entry ->
                if (!entry.isObject) {
                    record(COLUMNS_COLUMN, "entry [$index] must be a JSON object")
                    return emptyList()
                }
                val name = entry.requiredString("name")
                if (name == null) {
                    record(COLUMNS_COLUMN, "entry [$index] must have a non-empty string 'name'")
                    return emptyList()
                }
                val type = entry.requiredString("type")
                if (type == null) {
                    record(COLUMNS_COLUMN, "entry [$index] must have a non-empty string 'type'")
                    return emptyList()
                }
                parsed += SourceColumn(name, type)
            }
            return parsed
        }

        private fun parseDeclaredPaths(): List<String> {
            val column = row[DECLARED_PATHS_COLUMN]
            if (column == null || !column.isArray) {
                record(DECLARED_PATHS_COLUMN, "must be a JSON array")
                return emptyList()
            }
            val parsed = mutableListOf<String>()
            column.values().forEachIndexed { index, entry ->
                if (!entry.isString || entry.stringValue().isEmpty()) {
                    record(DECLARED_PATHS_COLUMN, "entry [$index] must be a non-empty string")
                    return emptyList()
                }
                parsed += entry.stringValue()
            }
            return parsed
        }

        private fun parseAccessAttributes(): List<SourceAccessAttribute> {
            val column = row[ACCESS_ATTRIBUTES_COLUMN] ?: return emptyList()
            if (!column.isArray) {
                record(ACCESS_ATTRIBUTES_COLUMN, "must be a JSON array")
                return emptyList()
            }
            val parsed = mutableListOf<SourceAccessAttribute>()
            column.values().forEachIndexed { index, entry ->
                val attribute = parseAccessAttributeEntry(entry, index) ?: return emptyList()
                parsed += attribute
            }
            return parsed
        }

        private fun parseAccessAttributeEntry(entry: JsonNode, index: Int): SourceAccessAttribute? {
            if (!entry.isObject) {
                record(ACCESS_ATTRIBUTES_COLUMN, "entry [$index] must be a JSON object")
                return null
            }
            val name = entry.requiredString("name")
            if (name == null) {
                record(ACCESS_ATTRIBUTES_COLUMN, "entry [$index] must have a non-empty string 'name'")
                return null
            }
            val type = entry.requiredString("type")
            if (type == null) {
                record(ACCESS_ATTRIBUTES_COLUMN, "entry [$index] must have a non-empty string 'type'")
                return null
            }
            val multipleNode = entry["multiple"]
            val multiple = when {
                multipleNode == null || multipleNode.isNull -> false
                multipleNode.isBoolean -> multipleNode.booleanValue()
                else -> {
                    record(ACCESS_ATTRIBUTES_COLUMN, "entry [$index] field 'multiple' must be a boolean")
                    return null
                }
            }
            return SourceAccessAttribute(name = name, type = type, multiple = multiple)
        }

        private fun parsePathTypes(): List<SourcePathType> {
            val column = row[PATH_TYPES_COLUMN]
            if (column == null || column.isNull) return emptyList()
            if (!column.isString) {
                record(PATH_TYPES_COLUMN, "must be a JSON string")
                return emptyList()
            }
            val raw = column.stringValue()
            if (raw.isBlank()) return emptyList()
            val tree = try {
                json.reader().with(DeserializationFeature.FAIL_ON_TRAILING_TOKENS).readTree(raw)
            } catch (_: JacksonException) {
                record(PATH_TYPES_COLUMN, "is not valid JSON")
                return emptyList()
            }
            if (!tree.isArray) {
                record(PATH_TYPES_COLUMN, "must be a JSON array")
                return emptyList()
            }
            val parsed = mutableListOf<SourcePathType>()
            tree.values().forEachIndexed { index, entry ->
                val pathType = parsePathTypeEntry(entry, index) ?: return emptyList()
                parsed += pathType
            }
            return parsed
        }

        private fun parsePathTypeEntry(entry: JsonNode, index: Int): SourcePathType? {
            if (!entry.isObject) {
                record(PATH_TYPES_COLUMN, "entry [$index] must be a JSON object")
                return null
            }
            val path = entry.requiredString("path")
            if (path == null) {
                record(PATH_TYPES_COLUMN, "entry [$index] must have a non-empty string 'path'")
                return null
            }
            val kind = entry.requiredString("kind")
            if (kind == null) {
                record(PATH_TYPES_COLUMN, "entry [$index] must have a non-empty string 'kind'")
                return null
            }
            val valueType = optionalPathTypeString(entry, "valueType", index) ?: return null
            val format = optionalPathTypeString(entry, "format", index) ?: return null
            val arrayDepth = optionalArrayDepth(entry, index) ?: return null
            return SourcePathType(
                path = path,
                kind = kind,
                valueType = valueType.value,
                format = format.value,
                arrayDepth = arrayDepth,
            )
        }

        private fun optionalPathTypeString(entry: JsonNode, field: String, index: Int): OptionalString? {
            val node = entry[field]
            if (node == null || node.isNull) return OptionalString.ABSENT
            if (!node.isString) {
                record(PATH_TYPES_COLUMN, "entry [$index] field '$field' must be a string or null")
                return null
            }
            return OptionalString(node.stringValue().takeIf { it.isNotEmpty() })
        }

        private fun optionalArrayDepth(entry: JsonNode, index: Int): Int? {
            val node = entry["arrayDepth"] ?: return 0
            val depth = node.nonNegativeInt()
            if (depth == null) {
                record(PATH_TYPES_COLUMN, "entry [$index] field 'arrayDepth' must be a non-negative integer")
                return null
            }
            return depth
        }

        private fun record(column: String, reason: String) {
            problems += "Invalid $CATALOG_TABLE column [$column] for [$database.$table] written by [$writer]: $reason."
        }
    }

    private class OptionalString(val value: String?) {
        companion object {
            val ABSENT = OptionalString(null)
        }
    }

    private fun stringOrEmpty(node: JsonNode?): String =
        if (node != null && node.isString) node.stringValue() else ""

    private fun JsonNode.requiredString(field: String): String? =
        get(field)?.takeIf { it.isString }?.stringValue()?.takeIf { it.isNotEmpty() }

    private fun JsonNode.nonNegativeInt(allowNumericString: Boolean = false): Int? = when {
        isIntegralNumber && canConvertToInt() && intValue() >= 0 -> intValue()
        allowNumericString && isString ->
            stringValue().takeIf { it.isNotEmpty() && it.all { ch -> ch in '0'..'9' } }?.toIntOrNull()
        else -> null
    }
}
