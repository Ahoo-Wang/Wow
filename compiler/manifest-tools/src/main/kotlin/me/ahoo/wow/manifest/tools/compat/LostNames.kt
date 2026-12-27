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

import me.ahoo.wow.manifest.CLASS_KEYWORD
import me.ahoo.wow.manifest.Manifest
import me.ahoo.wow.manifest.tools.ManifestChange
import me.ahoo.wow.manifest.tools.schema.JsonReading
import me.ahoo.wow.manifest.tools.schema.SchemaShapes
import me.ahoo.wow.manifest.tools.schema.SchemaShapes.TYPE
import java.io.File

/**
 * Field names stored values may still hold that no class in the baseline's `$defs` names in `x-wow-given-up` (#10491):
 * - [classes]: per JVM class (`x-wow-class`), removed computed (`readOnly`) properties and type-id properties left
 *   behind when a polymorphic type became a plain class;
 * - [subtypes]: per polymorphic base class (`x-wow-class`) and subtype type id, the field names of a subtype removed
 *   whole.
 *
 * A name a class explicitly gave up via `@JsonIgnoreProperties` lives in `$defs` (`x-wow-given-up`) and is not repeated
 * here. Raising an event's `@Revision` clears its unreachable entries; scheduled commands have no revision.
 */
internal data class LostNames(
    val classes: Map<String, Set<String>> = emptyMap(),
    val subtypes: Map<String, Map<String, Set<String>>> = emptyMap(),
) {
    fun isEmpty(): Boolean = classes.isEmpty() && subtypes.isEmpty()

    fun classesOf(className: String): Set<String> = classes[className].orEmpty()

    fun subtypesOf(baseClass: String): Map<String, Set<String>> = subtypes[baseClass].orEmpty()

    /** Remaps class keys (and `<class>#<path>` subtype keys) to every target class named in [renames]. */
    fun remap(renames: Map<String, Set<String>>): LostNames {
        if (renames.isEmpty() || isEmpty()) return this
        val nextClasses = linkedMapOf<String, MutableSet<String>>()
        classes.forEach { (cls, names) ->
            val targets = renames[cls].orEmpty().ifEmpty { setOf(cls) }
            targets.forEach { target -> nextClasses.getOrPut(target) { linkedSetOf() } += names }
        }
        val nextSubtypes = linkedMapOf<String, MutableMap<String, MutableSet<String>>>()
        subtypes.forEach { (key, byId) ->
            val owner = key.substringBefore('#')
            val suffix = key.substring(owner.length)
            val targets = renames[owner].orEmpty().ifEmpty { setOf(owner) }
            targets.forEach { target ->
                val bucket = nextSubtypes.getOrPut(target + suffix) { linkedMapOf() }
                byId.forEach { (id, names) -> bucket.getOrPut(id) { linkedSetOf() } += names }
            }
        }
        return LostNames(
            classes = nextClasses.mapValues { (_, v) -> v.toSortedSet() }.toSortedMap(),
            subtypes = nextSubtypes.mapValues { (_, byId) ->
                byId.mapValues { (_, v) -> v.toSortedSet() }.toSortedMap()
            }.toSortedMap(),
        )
    }

    /** Result of checking and pruning [LostNames] + old `x-wow-given-up` across an uncompared generator revision. */
    data class UncomparedCheck(val lostNames: LostNames, val refusals: List<ManifestChange>)

    /** Mutable accumulator filled during a [SchemaCompatibility.Comparison] and merged across matched alternatives. */
    class Collector {
        private val classes = linkedMapOf<String, MutableSet<String>>()
        private val subtypes = linkedMapOf<String, MutableMap<String, MutableSet<String>>>()
        val usedClasses = linkedSetOf<String>()
        val usedSubtypes = linkedSetOf<String>()

        fun markClassUsed(className: String) {
            usedClasses += className
        }

        fun markSubtypeUsed(baseKey: String) {
            usedSubtypes += baseKey
        }

        fun addClass(className: String, names: Collection<String>) {
            if (names.isEmpty()) return
            classes.getOrPut(className) { linkedSetOf() } += names
        }

        fun addSubtype(baseClass: String, typeId: String, names: Collection<String>) {
            if (names.isEmpty()) return
            subtypes.getOrPut(baseClass) { linkedMapOf() }.getOrPut(typeId) { linkedSetOf() } += names
        }

        fun merge(other: Collector) {
            other.classes.forEach { (className, names) -> addClass(className, names) }
            other.subtypes.forEach { (base, byId) ->
                byId.forEach { (typeId, names) -> addSubtype(base, typeId, names) }
            }
            usedClasses += other.usedClasses
            usedSubtypes += other.usedSubtypes
        }

        fun build(): LostNames = LostNames(
            classes = classes.filterValues { it.isNotEmpty() }.mapValues { (_, names) -> names.toSortedSet() }
                .toSortedMap(),
            subtypes = subtypes.mapValues { (_, byId) ->
                byId.filterValues { it.isNotEmpty() }.mapValues { (_, names) -> names.toSortedSet() }.toSortedMap()
            }.filterValues { it.isNotEmpty() }.toSortedMap(),
        )
    }

    companion object {
        val EMPTY = LostNames()
        private const val CLASSES = "classes"
        private const val SUBTYPES = "subtypes"
        private val ALLOWED_KEYS = setOf(CLASSES, SUBTYPES)

        fun read(file: File, raw: Any?): LostNames {
            val map = raw as? Map<*, *> ?: unreadable(
                file,
                "at ${Baseline.LOST_NAMES}: expected a JSON object, got ${SchemaShapes.jsonTypeName(raw)}",
            )
            map.keys.forEach { key ->
                val name = key.toString()
                if (name !in ALLOWED_KEYS) {
                    unreadable(
                        file,
                        "at ${Baseline.LOST_NAMES}.$name: unexpected property (expected $CLASSES or $SUBTYPES)",
                    )
                }
            }
            return LostNames(
                classes = if (CLASSES in map) readClasses(file, map[CLASSES]) else emptyMap(),
                subtypes = if (SUBTYPES in map) readSubtypes(file, map[SUBTYPES]) else emptyMap(),
            )
        }

        private fun readClasses(file: File, raw: Any?): Map<String, Set<String>> {
            val map = raw as? Map<*, *> ?: unreadable(
                file,
                "at ${Baseline.LOST_NAMES}.$CLASSES: expected a JSON object, got ${SchemaShapes.jsonTypeName(raw)}",
            )
            return map.entries.associate { (key, value) ->
                val className = key.toString()
                className to readNameList(file, "${Baseline.LOST_NAMES}.$CLASSES.$className", value)
            }.filterValues { it.isNotEmpty() }.toSortedMap()
        }

        private fun readSubtypes(file: File, raw: Any?): Map<String, Map<String, Set<String>>> {
            val map = raw as? Map<*, *> ?: unreadable(
                file,
                "at ${Baseline.LOST_NAMES}.$SUBTYPES: expected a JSON object, got ${SchemaShapes.jsonTypeName(raw)}",
            )
            return map.entries.associate { (baseKey, byIdRaw) ->
                val base = baseKey.toString()
                val byId = byIdRaw as? Map<*, *> ?: unreadable(
                    file,
                    "at ${Baseline.LOST_NAMES}.$SUBTYPES.$base: expected a JSON object, got " +
                        SchemaShapes.jsonTypeName(byIdRaw),
                )
                base to byId.entries.associate { (idKey, namesRaw) ->
                    val typeId = idKey.toString()
                    typeId to readNameList(file, "${Baseline.LOST_NAMES}.$SUBTYPES.$base.$typeId", namesRaw)
                }.filterValues { it.isNotEmpty() }.toSortedMap()
            }.filterValues { it.isNotEmpty() }.toSortedMap()
        }

        private fun readNameList(file: File, at: String, raw: Any?): Set<String> {
            val list = raw as? List<*> ?: unreadable(
                file,
                "at $at: expected a JSON array, got ${SchemaShapes.jsonTypeName(raw)}",
            )
            return list.mapTo(sortedSetOf()) { element ->
                (element as? String)?.takeIf { it.isNotBlank() } ?: unreadable(
                    file,
                    "at $at: expected a non-blank string, got ${SchemaShapes.jsonTypeName(element)}",
                )
            }
        }

        fun write(lost: LostNames): Map<String, Any?> = linkedMapOf<String, Any?>().apply {
            if (lost.classes.isNotEmpty()) {
                put(
                    CLASSES,
                    lost.classes.toSortedMap().mapValues { (_, names) -> names.sorted() },
                )
            }
            if (lost.subtypes.isNotEmpty()) {
                put(
                    SUBTYPES,
                    lost.subtypes.toSortedMap().mapValues { (_, byId) ->
                        byId.toSortedMap().mapValues { (_, names) -> names.sorted() }
                    },
                )
            }
        }

        /**
         * Across an uncompared schema generator revision change (`!existing.isCompared`), self-compares surviving
         * same-revision events and stored/scheduled commands in [current] against themselves with [existing]'s carried
         * [Baseline.lostNames], follows nested class renames and union-to-plain transitions by path, checks old
         * `$defs` `x-wow-given-up` names against [current], and refuses any kept guard that cannot be placed or any
         * hand-written `lostNames` entry that matched nothing (#10491).
         */
        fun checkAndPruneUncompared(
            existing: Baseline,
            current: Manifest,
            peers: List<Manifest>,
        ): UncomparedCheck = LostNamesAudit.checkAndPruneUncompared(existing, current, peers)

        /**
         * Refuses any entry in [existingLost] that neither matched a compared schema ([usedClasses] / [usedSubtypes])
         * nor is reachable from [existing]'s own event and command schemas (#10491).
         */
        fun unmatchedRefusals(
            existing: Manifest,
            existingLost: LostNames,
            usedClasses: Set<String>,
            usedSubtypes: Set<String>,
            remappedClasses: Map<String, Set<String>> = emptyMap(),
        ): List<ManifestChange> =
            LostNamesAudit.unmatchedRefusals(
                existing,
                existingLost,
                usedClasses,
                usedSubtypes,
                remappedClasses,
            )

        private fun unreadable(file: File, reason: String): Nothing = throw UnreadableBaselineException(file, reason)
    }
}

/**
 * Nearest enclosing named object on each side of a [SchemaCompatibility.Comparison] so property-level unions without
 * their own `x-wow-class` keep a stable `<enclosing class>#<path>` key across renames and `allOf` wrappers (#10491).
 */
internal data class EnclosingOwner(
    val oldClass: String? = null,
    val oldPath: String = "",
    val newClass: String? = null,
    val newPath: String = "",
    val oldAlias: Pair<String, String>? = null,
) {
    fun update(path: String, nextOldClass: String?, nextNewClass: String?): EnclosingOwner = EnclosingOwner(
        oldClass = nextOldClass ?: oldClass,
        oldPath = if (nextOldClass != null) path else oldPath,
        newClass = nextNewClass ?: newClass,
        newPath = if (nextNewClass != null) path else newPath,
        oldAlias = if (nextOldClass != null && nextNewClass != null) null else oldAlias,
    )

    fun withAlias(oldName: String, newName: String): EnclosingOwner =
        copy(oldAlias = (oldName to newName).takeIf { oldName != newName })

    fun keyFor(path: String, baselineSide: Boolean): String? {
        val owner = if (baselineSide) oldClass else newClass
        val basePath = if (baselineSide) oldPath else newPath
        if (owner == null) return null
        var rel = path.removePrefix(basePath).removePrefix(".")
        if (baselineSide && oldAlias != null) {
            val (from, to) = oldAlias
            rel = when {
                rel == to -> from
                rel.startsWith("$to.") || rel.startsWith("$to[") || rel.startsWith("$to{") ->
                    from + rel.removePrefix(to)
                else -> rel
            }
        }
        return rel.takeIf { it.isNotEmpty() }?.let { "$owner#$it" }
    }
}

/** The enclosing object class of [schema] (checking the typed `allOf` part as [ObjectReads.className] does). */
internal fun objectOwnerClass(schema: Map<String, Any?>, defs: Map<String, Any?>): String? {
    if (SchemaCompatibility.ALTERNATIVES.any { it in schema }) return null
    val own = SchemaShapes.parts(schema, defs).firstOrNull { TYPE in it } ?: schema
    return (own[CLASS_KEYWORD] as? String).takeUnless { JsonReading.wraps(schema, defs) }
}

/** Records each side's nearest enclosing named object so property-level unions keep a stable key. */
internal fun SchemaCompatibility.Comparison.updateEnclosingOwner(
    path: String,
    old: Map<String, Any?>,
    new: Map<String, Any?>,
) {
    val oldClass = objectOwnerClass(old, schemas.baselineDefs)
    val newClass = objectOwnerClass(new, schemas.currentDefs)
    if (oldClass != null || newClass != null) {
        enclosingOwner = enclosingOwner.update(path, oldClass, newClass)
    }
}

/**
 * The polymorphic base class `x-wow-class` of [schema] (unwrapping a nullable one-subtype union if needed). A union
 * that says where its type id is names its own class or, given by a property, has none: its one subtype's is another
 * (#10484).
 */
internal fun baseClassOf(schema: Map<String, Any?>, defs: Map<String, Any?>): String? {
    (schema[CLASS_KEYWORD] as? String)?.let { return it }
    if (SubtypeIds.declaresUnion(schema)) return null
    val keyword = SchemaCompatibility.ALTERNATIVES.singleOrNull { it in schema } ?: return null
    val alternatives = SchemaShapes.requireList(schema, keyword) ?: return null
    val nonNull = alternatives.filterNot { SchemaShapes.types(SchemaShapes.resolve(it, defs)) == setOf(SchemaShapes.NULL) }
    val sole = nonNull.singleOrNull() ?: return null
    return SchemaShapes.resolve(sole, defs)[CLASS_KEYWORD] as? String
}
