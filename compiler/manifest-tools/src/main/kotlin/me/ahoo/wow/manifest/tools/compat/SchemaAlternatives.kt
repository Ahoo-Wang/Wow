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

import me.ahoo.wow.manifest.tools.ChangeKind
import me.ahoo.wow.manifest.tools.ManifestChange
import me.ahoo.wow.manifest.tools.SchemaDirection
import me.ahoo.wow.manifest.tools.compat.SchemaCompatibility.Comparison
import me.ahoo.wow.manifest.tools.schema.SchemaShapes
import me.ahoo.wow.manifest.tools.schema.SchemaShapes.ALL_OF
import me.ahoo.wow.manifest.tools.schema.SchemaShapes.FALSE
import me.ahoo.wow.manifest.tools.schema.SchemaShapes.NULL
import me.ahoo.wow.manifest.tools.schema.SchemaShapes.ONE_OF
import me.ahoo.wow.manifest.tools.schema.SchemaShapes.TYPE
import me.ahoo.wow.manifest.tools.schema.SchemaShapes.covers
import me.ahoo.wow.manifest.tools.schema.SchemaShapes.discriminators
import me.ahoo.wow.manifest.tools.schema.SchemaShapes.effectiveTypes
import me.ahoo.wow.manifest.tools.schema.SchemaShapes.ownOrObjectTypes
import me.ahoo.wow.manifest.tools.schema.SchemaShapes.requireList
import me.ahoo.wow.manifest.tools.schema.SchemaShapes.resolve
import me.ahoo.wow.manifest.tools.schema.SchemaShapes.types

/**
 * The one member of [schema] when it is an `allOf` of exactly one member with nothing beside it but annotations
 * ([SchemaShapes.annotates]), as the generator writes a polymorphic type that has one subtype (#8960); null for any
 * other schema. Such a schema accepts what its member accepts, and what a union of that one member accepts.
 */
internal fun soleMember(schema: Map<String, Any?>): Any? {
    val members = schema[ALL_OF] as? List<*> ?: return null
    return members.singleOrNull()?.takeIf { schema.keys.all { it == ALL_OF || SchemaShapes.annotates(it) } }
}

/**
 * [schema] as it compares with [other]: a union of its [soleMember] when [other] is a union (`anyOf` or `oneOf`) and
 * [schema] is not, so that a polymorphic type that had one subtype and has several, or the other way round, compares
 * subtype by subtype (#8960); else [schema] as it is.
 */
internal fun asUnionAgainst(schema: Map<String, Any?>, other: Map<String, Any?>): Map<String, Any?> {
    // A union beside the `allOf` is a keyword of its own: no sole member.
    val keyword = SchemaCompatibility.ALTERNATIVES.firstOrNull { it in other } ?: return schema
    val member = soleMember(schema) ?: return schema
    return schema - ALL_OF + (keyword to listOf(member))
}

/**
 * [schema] as it compares with [other] when [schema] is a union (`anyOf` or `oneOf`) of one alternative beside `null`
 * (with nothing beside the union but annotations) and [other] is no union: that alternative resolved and made nullable
 * (its effective JSON types with `null`), so that a nullable one-subtype polymorphic type compares with a plain class
 * as its non-null form does (#8982); else [schema] as it is.
 */
internal fun asNullableAgainst(
    schema: Map<String, Any?>,
    defs: Map<String, Any?>,
    source: String,
    path: String,
    other: Map<String, Any?>,
): Map<String, Any?> {
    if (other === FALSE || SchemaCompatibility.ALTERNATIVES.any { it in other }) return schema
    val keyword = SchemaCompatibility.ALTERNATIVES.singleOrNull { it in schema } ?: return schema
    if (!schema.keys.all { it == keyword || SchemaShapes.annotates(it) }) return schema
    val alternatives = requireList(schema, keyword, source, path) ?: return schema
    val nonNull = alternatives.filterNot { types(resolve(it, defs, source = source, path = path)) == setOf(NULL) }
    if (nonNull.size != 1 || alternatives.size == 1) return schema
    val resolved = resolve(nonNull.single(), defs, source = source, path = path)
    if (SchemaCompatibility.ALTERNATIVES.any { it in resolved }) return schema
    val types = ownOrObjectTypes(resolved, defs, source, path) ?: return schema
    return resolved + (schema - keyword) + (TYPE to (types + NULL).sorted())
}

/**
 * `anyOf` / `oneOf`: each baseline alternative needs a current one that accepts it without a breaking change;
 * a current alternative that none of the baseline's matches is added. A schema without the keyword is a single
 * alternative accepting anything.
 */
internal fun Comparison.compareAlternatives(
    path: String,
    old: Map<String, Any?>,
    new: Map<String, Any?>,
    keyword: String,
) {
    if (keyword !in old && keyword !in new) return
    val oldAlternatives = requireList(old, keyword, schemas.baselineSource, path) ?: listOf(true)
    val newAlternatives = requireList(new, keyword, schemas.currentSource, path) ?: listOf(true)
    // The comparison of [old] to [new] at [at], null when it breaks; the pairs compared around it stay compared,
    // so a recursive alternative ends instead of looping. A rollout break does not keep an alternative from
    // matching. The changes of the one matched, none breaking, and its rollout breaks are reported at its index.
    val attempt = { at: String, old: Any?, new: Any? ->
        schemas.Comparison(direction, commandBody, comparing.toMutableSet(), rewriteRevision)
            .also { it.compare(at, old, new, null) }
    }
    val trial = { at: String, old: Any?, new: Any? ->
        attempt(at, old, new).takeIf { trial -> trial.changes.all { it.kind == ChangeKind.ADDITIVE } }
    }
    if (direction == SchemaDirection.OUTPUT) {
        compareProduced("$path.$keyword", keyword == ONE_OF, oldAlternatives, newAlternatives) { at, old, new ->
            trial(at, old, new)?.changes
        }
        return
    }
    // Each current alternative an old one matched, and whether it now accepts the old one's values unchanged.
    val matched = mutableMapOf<Int, Boolean>()
    oldAlternatives.forEachIndexed { index, alternative ->
        // An unchanged alternative first, then the first that still accepts its values: of `[number, integer]`,
        // `integer` is matched with `integer`, not with `number`, which accepts it too (#6880).
        val matches = newAlternatives.indices.mapNotNull { candidate ->
            val at = "$path.$keyword[$candidate]"
            trial(at, alternative, newAlternatives[candidate])?.let { candidate to it }
        }.ifEmpty { gained("$path.$keyword", alternative, newAlternatives) }
        val match = matches.firstOrNull { it.second.unchanged } ?: matches.firstOrNull()
        if (match == null) {
            // A stored value a current alternative still reads, a name it lost aside, reads (#8431).
            val read = direction == SchemaDirection.STORED && newAlternatives.indices.any { candidate ->
                attempt("$path.$keyword[$candidate]", alternative, newAlternatives[candidate]).changes
                    .none { it.kind == ChangeKind.UNREADABLE }
            }
            val at = "$path.$keyword[$index]"
            val description = "alternative no longer accepted"
            if (read) breaking(at, description) else refused(at, description)
        } else {
            // Unchanged only when every old alternative it matched is.
            matched.merge(match.first, match.second.unchanged, Boolean::and)
            changes += match.second.changes.filterNot { it in changes }
            rollouts += match.second.rollouts
        }
    }
    (newAlternatives.indices - matched.keys).forEach { additive("$path.$keyword[$it]", "alternative added") }
    if (keyword == ONE_OF) {
        compareExclusive(path, newAlternatives, newAlternatives.indices.filter { matched[it] != true })
    }
}

/**
 * The place among the current [alternatives] of the baseline's [alternative], still written as it was, whose class only
 * gained fields that the stored snapshots stay without ([snapshotsStay]), with its comparison, or none: each such
 * field is named, breaking as it is, rather than the alternative reported as no longer accepted (#10332).
 */
private fun Comparison.gained(path: String, alternative: Any?, alternatives: List<*>): List<Pair<Int, Comparison>> {
    val index = alternatives.indexOf(alternative)
    if (rewriteRevision == null || index < 0) return emptyList()
    val same = schemas.Comparison(direction, commandBody, comparing.toMutableSet(), rewriteRevision)
    same.compare("$path[$index]", alternative, alternative, null)
    val named = same.changes.all { it.kind == ChangeKind.ADDITIVE || SNAPSHOTS_STAY in it.description }
    return if (named) listOf(index to same) else emptyList()
}

/**
 * An output's alternatives at [path]: each value a current alternative produces needs an old alternative that
 * accepts it, an unchanged one taken first. Of a `oneOf` ([exclusive]) old clients refuse a value two old
 * alternatives accept (#6285), so the current alternative also needs each other old one it may share a value
 * with ([overlap]) to be [taken] whole by another current alternative, which the current `oneOf` then gives
 * that shared value to instead: removing or narrowing an alternative another overlaps breaks.
 */
private fun Comparison.compareProduced(
    path: String,
    exclusive: Boolean,
    oldAlternatives: List<*>,
    newAlternatives: List<*>,
    trial: (String, Any?, Any?) -> List<ManifestChange>?,
) {
    val matched = mutableSetOf<Int>()
    newAlternatives.forEachIndexed { index, alternative ->
        val at = "$path[$index]"
        val candidates = oldAlternatives.indices.mapNotNull { old ->
            trial(at, oldAlternatives[old], alternative)?.let { old to it }
        }
        val match = candidates.firstOrNull { (_, found) -> found.isEmpty() } ?: candidates.firstOrNull()
        if (match == null) {
            breaking(at, "alternative added")
            return@forEachIndexed
        }
        val (matchedOld, matchedChanges) = match
        matched += matchedOld
        changes += matchedChanges
        if (!exclusive) return@forEachIndexed
        oldAlternatives.indices.filter { old ->
            old != matchedOld && overlap(
                oldAlternatives[old],
                schemas.baselineDefs,
                schemas.baselineSource,
                "$path[$old]",
                alternative,
                schemas.currentDefs,
                schemas.currentSource,
                at,
            ) &&
                newAlternatives.indices.none { it != index && taken(path, oldAlternatives[old], newAlternatives[it]) }
        }.forEach { old ->
            breaking(at, "alternative produces a value old alternative $old accepts too: refused")
        }
    }
    (oldAlternatives.indices - matched).forEach { additive("$path[$it]", "alternative no longer produced") }
}

/** Whether [new] accepts every value [old] accepts: compared as an input, nothing breaks. */
private fun Comparison.taken(path: String, old: Any?, new: Any?): Boolean {
    val trial = schemas.Comparison(SchemaDirection.INPUT, commandBody = false, comparing.toMutableSet())
    trial.compare(path, old, new, null)
    return trial.changes.none { it.kind == ChangeKind.BREAKING }
}

/**
 * A value of `oneOf` matches exactly one of its [alternatives]: each one [grown] (added, or accepting more) that
 * may accept a value another one accepts breaks a value old clients sent, which now matches both. Two
 * alternatives are told apart by their JSON types, or by a property both require whose values cannot coincide
 * (a subtype's discriminator, `kind: {"const": "card"}` against `"bank"`); any other difference is not proven.
 */
private fun Comparison.compareExclusive(path: String, alternatives: List<*>, grown: List<Int>) {
    grown.forEach { index ->
        alternatives.indices.filter { it != index && (it !in grown || it > index) }
            .filter {
                overlap(
                    alternatives[index],
                    schemas.currentDefs,
                    schemas.currentSource,
                    "$path.$ONE_OF[$index]",
                    alternatives[it],
                    schemas.currentDefs,
                    schemas.currentSource,
                    "$path.$ONE_OF[$it]",
                )
            }
            .forEach {
                breaking(
                    "$path.$ONE_OF[$index]",
                    "alternative overlaps alternative $it: a value both accept is refused"
                )
            }
    }
}

/**
 * Whether two alternatives may accept one value: no property both require has values that cannot coincide
 * ([discriminators]), and they share an allowed JSON type across their `allOf` members ([effectiveTypes]; an
 * `integer` is a `number`).
 */
private fun overlap(
    left: Any?,
    leftDefs: Map<String, Any?>,
    leftSource: String,
    leftPath: String,
    right: Any?,
    rightDefs: Map<String, Any?>,
    rightSource: String,
    rightPath: String,
): Boolean {
    val rightValues = discriminators(right, rightDefs, rightSource, rightPath)
    val apart = discriminators(left, leftDefs, leftSource, leftPath).any { (name, values) ->
        rightValues[name]?.let { values.intersect(it).isEmpty() } == true
    }
    if (apart) return false
    val leftTypes = effectiveTypes(left, leftDefs, leftSource, leftPath)
    val rightTypes = effectiveTypes(right, rightDefs, rightSource, rightPath)
    if (leftTypes?.isEmpty() == true || rightTypes?.isEmpty() == true) return false
    if (leftTypes == null || rightTypes == null) return true
    return leftTypes.any { covers(rightTypes, it) } || rightTypes.any { covers(leftTypes, it) }
}
