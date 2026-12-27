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

package me.ahoo.wow.manifest.tools.compat

import me.ahoo.wow.manifest.Manifest
import me.ahoo.wow.manifest.tools.schema.MalformedSchemaException
import me.ahoo.wow.manifest.tools.schema.SchemaShapes
import me.ahoo.wow.manifest.tools.schema.SchemaShapes.ADDITIONAL_PROPERTIES
import me.ahoo.wow.manifest.tools.schema.SchemaShapes.ITEMS
import java.io.File

/**
 * Legacy removed-field members (`eventTombstones`, or `fields` / `$defs` inside `storedCommands`) found in an older
 * baseline file (#10491): refused with a listing of every recorded field and step-by-step migration instructions.
 */
internal data class LegacyRemovedFields(
    val eventTombstones: Map<String, LegacyEvent>,
    val storedCommands: Map<String, List<LegacyField>>,
) {
    data class LegacyEvent(val revision: Int?, val fields: List<LegacyField>)

    data class LegacyField(val path: String, val note: String?) {
        fun render(): String = if (note == null) path else "$path ($note)"
    }

    fun listingLines(current: Manifest? = null): List<String> = buildList {
        eventTombstones.toSortedMap().forEach { (key, event) ->
            val rev = event.revision?.let { ", revision $it" }.orEmpty()
            val root = current?.let { findBodySchema(it, key, isCommand = false) }
            val fields = event.fields.joinToString(", ") { renderField(it, root, current) }.ifEmpty { "(no fields)" }
            add("eventTombstones of $key$rev: $fields")
        }
        storedCommands.toSortedMap().forEach { (key, fields) ->
            val root = current?.let { findBodySchema(it, key, isCommand = true) }
            val rendered = fields.joinToString(", ") { renderField(it, root, current) }.ifEmpty { "(legacy \$defs)" }
            add("storedCommands of $key: $rendered")
        }
    }

    fun refusalMessage(
        owner: String,
        baselineName: String,
        updateTask: String,
        current: Manifest? = null,
    ): String = buildString {
        append("$owner has a Manifest baseline ($baselineName) that keeps removed fields with the shape each had. ")
        append("A baseline keeps names alone now (#10491). It lists:\n")
        listingLines(current).forEach { append("  - ").append(it).append('\n') }
        val subtypeHints = current?.let { collectSubtypeHints(it) }.orEmpty()
        append(
            "1. Leave a name alone where one property already takes it over with @JsonAlias. Otherwise name each in " +
                "@JsonIgnoreProperties on the class that held it, unless it is named there already (with " +
                "allowGetters = true where the class computes it now), or raise the event's @Revision with an " +
                "@Upgrade. Where an object on the path is computed now or gone, name that object. A field of a " +
                "subtype the type no longer has goes into $baselineName by hand under \"${Baseline.LOST_NAMES}\": " +
                "{\"subtypes\": {\"<class of the type, or <nearest enclosing class>#<path> for a property-level " +
                "union>\": {\"<type id>\": [\"<name>\"]}}} (or, if the type is now a plain class, name it in " +
                "@JsonIgnoreProperties on that class).\n",
        )
        if (subtypeHints.isNotEmpty()) {
            subtypeHints.forEach { append("   ").append(it).append('\n') }
        }
        append(
            "2. Delete ${Baseline.LEGACY_EVENT_TOMBSTONES}, and fields and \$defs of each " +
                "${Baseline.STORED_COMMANDS} entry; keep the entry as {}.\n",
        )
        append("3. Run $updateTask, review the diff and commit it.\n")
        append(
            "A name left out of step 1 is no longer guarded. " +
                "-Pwow.manifest.allowBreaking -Pwow.manifest.discardHistory does step 2 and still compares the rest.",
        )
    }

    private fun renderField(field: LegacyField, rootSchema: String?, current: Manifest?): String {
        val isPlain = "anyOf[" !in field.path && "oneOf[" !in field.path
        if (isPlain && rootSchema != null && current != null) {
            val aliasOwner = aliasHeirIn(rootSchema, field.path, current.defs)
            if (aliasOwner != null) return "${field.path} (read by $aliasOwner via @JsonAlias, nothing to do)"
        }
        return field.render()
    }

    private fun collectSubtypeHints(current: Manifest): List<String> {
        val pasteSubtypes = linkedMapOf<String, MutableMap<String, MutableSet<String>>>()
        val plainHints = linkedSetOf<String>()
        val entries = eventTombstones.map { (k, v) -> Triple(k, false, v.fields) } +
            storedCommands.map { (k, v) -> Triple(k, true, v) }
        entries.forEach { (key, isCommand, fields) ->
            val root = findBodySchema(current, key, isCommand) ?: return@forEach
            fields.forEach { field ->
                val parsed = SUBTYPE_PATH.matchEntire(field.path) ?: return@forEach
                val prefix = parsed.groupValues[1].removeSuffix(".")
                val typeId = parsed.groupValues[2]
                val leaf = parsed.groupValues[3]
                val target = resolvePathOwner(root, prefix, current.defs) ?: return@forEach
                val isUnion = SchemaCompatibility.ALTERNATIVES.any { it in target.schema } ||
                    soleMember(target.schema) != null ||
                    SubtypeIds.loneSubtypeOf(target.schema, current.defs) != null
                if (isUnion) {
                    val unionKey = baseClassOf(target.schema, current.defs)
                        ?: target.enclosing.keyFor(target.path, baselineSide = false)
                    if (unionKey != null) {
                        pasteSubtypes.getOrPut(unionKey) { linkedMapOf() }.getOrPut(typeId) { linkedSetOf() } += leaf
                    }
                } else {
                    val cls = objectOwnerClass(target.schema, current.defs) ?: "the plain class"
                    plainHints += "For ${field.path}: the type is now plain class $cls; name \"$leaf\" in " +
                        "@JsonIgnoreProperties on $cls."
                }
            }
        }
        return buildList {
            if (pasteSubtypes.isNotEmpty()) {
                val inner = pasteSubtypes.toSortedMap().entries.joinToString(", ") { (k, byId) ->
                    val ids = byId.toSortedMap().entries.joinToString(", ") { (id, names) ->
                        "\"$id\": [${names.sorted().joinToString(", ") { "\"$it\"" }}]"
                    }
                    "\"$k\": {$ids}"
                }
                add("Paste under \"${Baseline.LOST_NAMES}\": {\"subtypes\": {$inner}}")
            }
            addAll(plainHints)
        }
    }

    private data class PathTarget(val schema: Map<String, Any?>, val enclosing: EnclosingOwner, val path: String)

    private fun findBodySchema(manifest: Manifest, fullKey: String, isCommand: Boolean): String? {
        val parts = fullKey.split('.')
        if (parts.size < 3) return null
        val ctx = manifest.contexts.firstOrNull { it.name == parts[0] } ?: return null
        val agg = ctx.aggregates.firstOrNull { it.name == parts[1] } ?: return null
        val name = parts.drop(2).joinToString(".")
        val scope = "${ctx.name}.${agg.name}"
        return if (isCommand) {
            agg.commands.firstOrNull {
                it.name == name || it.aliases.any { alias -> sameStoredName(scope, name, alias) }
            }?.schema
        } else {
            agg.events.firstOrNull {
                it.name == name || it.aliases.any { alias -> sameStoredName(scope, name, alias) }
            }?.schema
        }
    }

    private fun aliasHeirIn(rootSchema: String, fieldPath: String, defs: Map<String, Any?>): String? {
        val lastDot = fieldPath.lastIndexOf('.')
        val prefix = if (lastDot < 0) "" else fieldPath.substring(0, lastDot)
        val leaf = if (lastDot < 0) fieldPath else fieldPath.substring(lastDot + 1)
        val owner = resolvePathOwner(rootSchema, prefix, defs)?.schema ?: return null
        val parent = unwrapLoneAlternative(owner, defs) ?: owner
        if (!isObject(parent, defs)) return null
        val reads = ObjectReads(parent, defs)
        return reads.of(leaf).by.singleOrNull()?.takeIf { it != leaf }
    }

    private fun resolvePathOwner(rootSchema: String, prefix: String, defs: Map<String, Any?>): PathTarget? {
        var current = SchemaShapes.resolve(mapOf("\$ref" to rootSchema), defs)
        var enclosing = EnclosingOwner()
        var walked = ""
        objectOwnerClass(current, defs)?.let { enclosing = enclosing.update(walked, it, it) }
        if (prefix.isEmpty()) return PathTarget(current, enclosing, walked)
        for (segment in prefix.split('.')) {
            val isList = segment.endsWith("[]")
            val isMap = segment.endsWith("{}")
            val propName = segment.removeSuffix("[]").removeSuffix("{}")
            // A recorded path goes into a type of one subtype as into its subtype, as it was written then (#10484).
            unwrapLoneAlternative(current, defs)?.let { lone ->
                current = lone
                objectOwnerClass(lone, defs)?.let { enclosing = enclosing.update(walked, it, it) }
            }
            val nextRaw = SchemaShapes.objectProperties(current, defs)[propName] ?: return null
            walked = "$walked.$propName"
            current = SchemaShapes.resolve(nextRaw, defs)
            objectOwnerClass(current, defs)?.let { enclosing = enclosing.update(walked, it, it) }
            if (isList) {
                walked = "$walked[]"
                current = SchemaShapes.resolve(current[ITEMS] ?: return null, defs)
                objectOwnerClass(current, defs)?.let { enclosing = enclosing.update(walked, it, it) }
            } else if (isMap) {
                walked = "$walked{}"
                current = SchemaShapes.resolve(current[ADDITIONAL_PROPERTIES] ?: return null, defs)
                objectOwnerClass(current, defs)?.let { enclosing = enclosing.update(walked, it, it) }
            }
        }
        return PathTarget(current, enclosing, walked)
    }

    companion object {
        private const val REVISION = "revision"
        private const val FIELDS = "fields"
        private const val DEFS = "\$defs"
        private val SUBTYPE_PATH = Regex("""^(.*?)(?:anyOf|oneOf)\[[^=\]]*="([^"]+)"\]\.([^.\[]+)$""")

        fun read(file: File, tree: Map<*, *>): LegacyRemovedFields? {
            val hasEvents = Baseline.LEGACY_EVENT_TOMBSTONES in tree
            val events = if (hasEvents) readEvents(file, tree[Baseline.LEGACY_EVENT_TOMBSTONES]) else emptyMap()
            val commands = readCommandLegacy(file, tree[Baseline.STORED_COMMANDS])
            if (!hasEvents && commands.isEmpty()) return null
            return LegacyRemovedFields(events, commands)
        }

        private fun readEvents(file: File, raw: Any?): Map<String, LegacyEvent> {
            val entries = raw as? Map<*, *> ?: throw UnreadableBaselineException(
                file,
                "at ${Baseline.LEGACY_EVENT_TOMBSTONES}: expected a JSON object, got ${SchemaShapes.jsonTypeName(raw)}",
            )
            return entries.entries.associate { (key, value) ->
                val entryKey = key.toString()
                val at = "${Baseline.LEGACY_EVENT_TOMBSTONES}.$entryKey"
                val entry = value as? Map<*, *> ?: throw UnreadableBaselineException(
                    file,
                    "at $at: expected a JSON object, got ${SchemaShapes.jsonTypeName(value)}",
                )
                val rev = (entry[REVISION] as? Number)?.toInt()
                val defs = readLegacyObject(file, "$at.$DEFS", entry, DEFS)
                val fields = readFields(file, "$at.$FIELDS", entry, defs)
                entryKey to LegacyEvent(rev, fields)
            }.toSortedMap()
        }

        private fun readCommandLegacy(file: File, raw: Any?): Map<String, List<LegacyField>> {
            val entries = raw as? Map<*, *> ?: return emptyMap()
            val result = sortedMapOf<String, List<LegacyField>>()
            entries.forEach { (key, value) ->
                val entry = value as? Map<*, *> ?: return@forEach
                if (FIELDS !in entry && DEFS !in entry) return@forEach
                val at = "${Baseline.STORED_COMMANDS}.$key"
                val defs = readLegacyObject(file, "$at.$DEFS", entry, DEFS)
                result[key.toString()] = readFields(file, "$at.$FIELDS", entry, defs)
            }
            return result
        }

        private fun readLegacyObject(file: File, at: String, entry: Map<*, *>, key: String): Map<String, Any?> {
            if (key !in entry) return emptyMap()
            val raw = entry[key] as? Map<*, *> ?: throw UnreadableBaselineException(
                file,
                "at $at: expected a JSON object, got ${SchemaShapes.jsonTypeName(entry[key])}",
            )
            return raw.entries.associate { it.key.toString() to it.value }
        }

        private fun readFields(
            file: File,
            at: String,
            entry: Map<*, *>,
            defs: Map<String, Any?>,
        ): List<LegacyField> {
            if (FIELDS !in entry) return emptyList()
            val fields = entry[FIELDS] as? Map<*, *> ?: throw UnreadableBaselineException(
                file,
                "at $at: expected a JSON object, got ${SchemaShapes.jsonTypeName(entry[FIELDS])}",
            )
            return fields.entries.sortedBy { it.key.toString() }.map { (key, schema) ->
                val path = key.toString()
                val readOnly = try {
                    SchemaShapes.isReadOnly(schema, defs)
                } catch (failure: MalformedSchemaException) {
                    throw UnreadableBaselineException(file, "at $at.$path: ${failure.message}", failure)
                }
                val note = when {
                    readOnly -> "computed"
                    SubtypeIds.isTypeId(schema) -> "a type id"
                    "anyOf[" in path || "oneOf[" in path -> "of a subtype"
                    else -> null
                }
                LegacyField(path, note)
            }
        }
    }
}
