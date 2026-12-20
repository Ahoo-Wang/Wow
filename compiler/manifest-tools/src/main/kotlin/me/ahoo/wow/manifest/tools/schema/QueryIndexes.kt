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

package me.ahoo.wow.manifest.tools.schema

import me.ahoo.wow.api.query.QueryField
import me.ahoo.wow.api.query.annotation.QueryIndex
import me.ahoo.wow.manifest.Manifest
import me.ahoo.wow.manifest.SchemaDialect
import me.ahoo.wow.manifest.SchemaDialect.Role
import me.ahoo.wow.spi.json.query.SnapshotFields
import java.security.MessageDigest

/**
 * The query indexes an aggregate state declares with `@QueryIndex`, written to the root of the state
 * schema as `"x-wow-index": [{"name": "…", "keys": ["state.status", "state.createdAt"]}]` (with an optional
 * `"descending": ["state.createdAt"]` when any key after the leading one is descending): one entry per
 * annotation, the class-level ones first, then the property ones in the order of the schema's properties.
 *
 * - On a state property the property leads: its first key is `state.<the property's JSON name>`, and `on` stays
 *   empty. On the state class `on` is required and leads, with no sort direction. `with` lists the further keys, in
 *   order, each optionally followed by ` desc` (or ` asc`, case-insensitive).
 * - Every key is a logical path of the snapshot query model, as the start plans it: one of its leaf system fields
 *   ([SYSTEM_FIELDS], the snapshot model's [QueryAliasPlaces.SNAPSHOT_SYSTEM] but the objects and maps), an access
 *   attribute the aggregate declares (`access.<name>`), or a `state.` path the state schema holds, through nested
 *   objects, array items and a tuple's positions, `$ref`s and unions. Each of its segments is one a query path reads
 *   ([QueryField.isSegment]), whatever the property's JSON name. No key repeats in one index. Whether the store can match, range or sort
 *   it is the store's: a date string (`format: date-time`) is refused at the start on PostgreSQL and MongoDB, where it
 *   only exists, and indexed on Elasticsearch.
 * - An empty `name` is derived: `ix_<aggregate>_<keys>`, each in snake case with its dots as `_` (and `_desc` for a
 *   descending key); one longer than 63
 *   characters, PostgreSQL's identifier limit, keeps its first 54 and appends `_` and 8 hex digits of the SHA-256 of
 *   the whole name. Names are unique within a bounded context.
 * - A state class whose schema declares indexes is the state of one aggregate only, which the derived names name.
 */
internal object QueryIndexes {
    /** The snapshot model's system fields an index may name: its leaves, not the objects and maps that hold them. */
    val SYSTEM_FIELDS: Set<String> = QueryAliasPlaces.SNAPSHOT_SYSTEM - setOf(
        SnapshotFields.ACCESS,
        SnapshotFields.SCHEDULES,
        SnapshotFields.OPERATOR,
        SnapshotFields.FIRST_OPERATOR,
    )
    const val MAX_NAME_LENGTH = 63
    private const val HASH_LENGTH = 8
    private const val STATE_PREFIX = "state."
    private const val ACCESS_PREFIX = "${SnapshotFields.ACCESS}."
    private const val MAX_SCHEMA_DEPTH = 64
    private val DIRECTION = Regex("""^(.+?)\s+(asc|desc)$""", RegexOption.IGNORE_CASE)

    private data class ParsedKey(val path: String, val descending: Boolean)

    private fun parseKey(raw: String): ParsedKey {
        val match = DIRECTION.matchEntire(raw) ?: return ParsedKey(raw, false)
        return ParsedKey(match.groupValues[1], match.groupValues[2].equals("desc", ignoreCase = true))
    }

    /**
     * The indexes [aggregate]'s [state] declares, as the `x-wow-index` entries; validated against [defs] and the
     * aggregate's [access] attributes, by name.
     */
    fun of(
        aggregate: String,
        state: Class<*>,
        propertyIndexes: List<PropertyIndex>,
        defs: Map<String, Any?>,
        access: List<String>,
        stateKey: String = state.name,
    ): List<Map<String, Any>> {
        val classIndexes = state.getAnnotationsByType(QueryIndex::class.java).map { index ->
            val on = index.on
            check(on.isNotEmpty()) {
                "@QueryIndex on the state class ${state.name} must name its leading key in on."
            }
            check(!DIRECTION.matches(on)) {
                "@QueryIndex on the state class ${state.name}: the leading key [$on] takes no sort direction " +
                    "(the store reads an index in both directions); put a direction on a key in with instead."
            }
            index to on
        }
        val declared = classIndexes + propertyIndexes.map { it.index to it.path }
        return declared.map { (index, leading) ->
            val parsed = listOf(ParsedKey(leading, false)) + index.with.map(::parseKey)
            val keys = parsed.map { it.path }
            val descending = parsed.filter { it.descending }.map { it.path }
            val declarer = "@QueryIndex(${index.name.ifEmpty { keys.joinToString() }}) of ${state.name}"
            keys.groupBy { it }.filterValues { it.size > 1 }.keys.let { repeated ->
                check(repeated.isEmpty()) { "$declarer repeats the key ${repeated.joinToString()}." }
            }
            keys.forEach { key ->
                check(key in access.map { "$ACCESS_PREFIX$it" } || isKnownPath(key, stateKey, defs)) {
                    "$declarer has the unknown key [$key]: a key is one of ${SYSTEM_FIELDS.joinToString()}, an " +
                        "access.<name> its aggregate declares, or a state.* path of the state schema."
                }
                // A key the schema holds under a JSON name a path cannot read: the start would refuse it.
                key.split('.').firstOrNull { !QueryField.isSegment(it) }?.let { segment ->
                    error(
                        "$declarer has the key [$key], whose segment [$segment] no query path reads: a property's " +
                            "name is a segment of letters, digits, `_` and `-` (`@` before it allowed), or a path " +
                            "reads it as another; rename the property (@JsonProperty) or index another key.",
                    )
                }
            }
            buildMap<String, Any> {
                put("name", index.name.ifEmpty { defaultName(aggregate, keys, descending.toSet()) })
                put("keys", keys)
                if (descending.isNotEmpty()) put("descending", descending)
            }
        }
    }

    /** The derived name of an index of [aggregate] on [keys] (with [descending] keys noted): at most [MAX_NAME_LENGTH] characters. */
    fun defaultName(aggregate: String, keys: List<String>, descending: Set<String> = emptySet()): String {
        val parts = keys.map { if (it in descending) "$it desc" else it }
        val name = (listOf("ix", aggregate) + parts).joinToString("_") { it.snakeCase() }
        if (name.length <= MAX_NAME_LENGTH) return name
        val digest = MessageDigest.getInstance("SHA-256").digest(name.toByteArray())
        val hash = digest.joinToString("") { "%02x".format(it) }.take(HASH_LENGTH)
        return name.take(MAX_NAME_LENGTH - HASH_LENGTH - 1).trimEnd('_') + "_" + hash
    }

    private fun String.snakeCase(): String =
        replace(Regex("([a-z0-9])([A-Z])"), "$1_$2")
            .replace(Regex("[^A-Za-z0-9]+"), "_")
            .trim('_')
            .lowercase()

    private fun isKnownPath(key: String, stateKey: String, defs: Map<String, Any?>): Boolean {
        if (key in SYSTEM_FIELDS) return true
        if (!key.startsWith(STATE_PREFIX)) return false
        val segments = key.removePrefix(STATE_PREFIX).split('.')
        if (segments.any { it.isEmpty() }) return false
        return holds(defs[stateKey], segments, defs, 0)
    }

    /** Whether [schema] holds the property path [segments]. */
    private fun holds(schema: Any?, segments: List<String>, defs: Map<String, Any?>, depth: Int): Boolean {
        if (schema !is Map<*, *> || depth > MAX_SCHEMA_DEPTH) return false
        if (segments.isEmpty()) return true
        val next = depth + 1
        (schema["\$ref"] as? String)?.let { ref ->
            if (holds(defs[Manifest.schemaKey(ref)], segments, defs, next)) return true
        }
        val property = (schema["properties"] as? Map<*, *>)?.get(segments.first())
        if (property != null && holds(property, segments.drop(1), defs, next)) return true
        if (holds(schema["items"], segments, defs, next)) return true
        return AT_PATH.any { keyword ->
            (schema[keyword] as? List<*>).orEmpty().any { holds(it, segments, defs, next) }
        }
    }

    /**
     * The keywords whose schemas are read at the path they stand at: a tuple's positions (`prefixItems`), which a query
     * reads as the array's items as it does `items`, and the parts and alternatives of a value; as
     * [QueryAliasPlaces.AT_PATH] reads them.
     */
    internal val AT_PATH = SchemaDialect.keywords(Role.POSITION, Role.PART, Role.ALTERNATIVE)
}
