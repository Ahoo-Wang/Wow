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
import me.ahoo.wow.manifest.SchemaDialect
import me.ahoo.wow.manifest.tools.ChangeKind
import me.ahoo.wow.manifest.tools.SchemaDirection
import me.ahoo.wow.manifest.tools.compat.SchemaCompatibility.Comparison
import me.ahoo.wow.manifest.tools.schema.JsonReading
import me.ahoo.wow.manifest.tools.schema.SchemaShapes
import me.ahoo.wow.manifest.tools.schema.SchemaShapes.ALL_OF
import me.ahoo.wow.manifest.tools.schema.SchemaShapes.FALSE
import me.ahoo.wow.manifest.tools.schema.SchemaShapes.NULL
import me.ahoo.wow.manifest.tools.schema.SchemaShapes.NULL_SCHEMA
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
 * ([SchemaShapes.annotates]), as the generator wrote a polymorphic type that has one subtype (#8960) before each was a
 * union that says where its type id is (#10484); null for any other schema. Such a schema accepts what its member
 * accepts, and what a union of that one member accepts.
 */
internal fun soleMember(schema: Map<String, Any?>): Any? {
    val members = schema[ALL_OF] as? List<*> ?: return null
    return members.singleOrNull()?.takeIf { schema.keys.all { it == ALL_OF || SchemaShapes.annotates(it) } }
}

/**
 * [schema] as it compares with [other]:
 * - a union of its [soleMember] when [other] is a union (`anyOf` or `oneOf`) and [schema] is not, so that a
 *   polymorphic type that had one subtype and has several, or the other way round, compares subtype by subtype (#8960);
 * - a union of `null` and its one non-null alternative's [soleMember] (with that alternative's annotations carried
 *   onto the union, as [SchemaShapes.resolve] does for a multi-subtype nullable union) when [schema] is a nullable
 *   one-subtype polymorphic type and [other] is a union or a one-subtype polymorphic type (#10799);
 * - a union of [schema] alone when it is no union and [other] is one of one subtype that says where its type id is, if
 *   [wrapPlain]: what the class was is read by that subtype (#10484);
 * - else [schema] as it is.
 */
internal fun asUnionAgainst(
    schema: Map<String, Any?>,
    other: Map<String, Any?>,
    defs: Map<String, Any?> = emptyMap(),
    source: String = "",
    path: String = "",
    wrapPlain: Boolean = false,
): Map<String, Any?> {
    val otherKeyword = SchemaCompatibility.ALTERNATIVES.firstOrNull { it in other }
    soleMember(schema)?.let { member ->
        val keyword = otherKeyword ?: return schema
        return schema - ALL_OF + (keyword to listOf(member))
    }
    if (wrapPlain && isSingleTypedUnion(other, otherKeyword) && isPlainSchema(schema)) {
        return mapOf(otherKeyword!! to listOf(schema))
    }
    val (own, resolved) = loneNonNullAlternative(schema, defs, source, path) ?: return schema
    val keyword = otherKeyword ?: own.takeIf { soleMember(other) != null } ?: return schema
    val member = soleMember(resolved) ?: return schema
    return (resolved - ALL_OF) + (schema - own) + (keyword to listOf(NULL_SCHEMA, member))
}

private fun isSingleTypedUnion(schema: Map<String, Any?>, keyword: String?): Boolean =
    keyword != null && SchemaDialect.TYPE_ID in schema && (schema[keyword] as? List<*>)?.size == 1

private fun isPlainSchema(schema: Map<String, Any?>): Boolean =
    schema !== FALSE && SchemaCompatibility.ALTERNATIVES.none { it in schema }

/**
 * [schema] as it compares with [other] when [schema] is a union (`anyOf` or `oneOf`) of one non-null alternative
 * (with nothing beside the union but annotations) and [other] is no union: that resolved alternative, so that a
 * one-subtype polymorphic type compares with a plain class as its single subtype (#10484), of that subtype's class
 * ([besideSubtype]); else [schema] as it is.
 */
internal fun asSingleAgainst(
    schema: Map<String, Any?>,
    defs: Map<String, Any?>,
    source: String = "",
    path: String = "",
    other: Map<String, Any?>,
): Map<String, Any?> {
    if (other === FALSE || SchemaDialect.TYPE_ID !in schema || SchemaCompatibility.ALTERNATIVES.any { it in other }) {
        return schema
    }
    val keyword = SchemaCompatibility.ALTERNATIVES.singleOrNull { it in schema } ?: return schema
    if (!schema.keys.all { it == keyword || SchemaShapes.annotates(it) }) return schema
    val alternatives = requireList(schema, keyword, source, path) ?: return schema
    val only = alternatives.singleOrNull() ?: return schema
    val resolved = resolve(only, defs, source = source, path = path)
    if (resolved === FALSE || SchemaCompatibility.ALTERNATIVES.any { it in resolved }) return schema
    return resolved + besideSubtype(schema, keyword)
}

/**
 * What a [union] of one subtype says beside it under [keyword], for that subtype. A union that says where its type id
 * is names the class of the type, which is not its subtype's: the names an object lost are kept by its own class
 * ([LostNames.classes], #10491), and a wrapper is told by holding a value of its own ([JsonReading.wraps]).
 */
private fun besideSubtype(union: Map<String, Any?>, keyword: String): Map<String, Any?> =
    if (SchemaDialect.TYPE_ID in union) union - keyword - CLASS_KEYWORD else union - keyword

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
    val (keyword, resolved) = loneNonNullAlternative(schema, defs, source, path) ?: return schema
    if (SchemaCompatibility.ALTERNATIVES.any { it in resolved }) return schema
    val types = ownOrObjectTypes(resolved, defs, source, path) ?: return schema
    val lifted = buildMap<String, Any?> {
        if (TYPE !in resolved) {
            val body = SchemaShapes.parts(resolved, defs).firstOrNull { TYPE in it }
            if (body != null) {
                if (JsonReading.GIVEN_UP !in resolved && JsonReading.GIVEN_UP in body) {
                    put(JsonReading.GIVEN_UP, body[JsonReading.GIVEN_UP])
                }
                if (CLASS_KEYWORD in body) {
                    put(CLASS_KEYWORD, body[CLASS_KEYWORD])
                }
            }
        }
    }
    return resolved + besideSubtype(schema, keyword) + lifted + (TYPE to (types + NULL).sorted())
}

/**
 * The union keyword and resolved sole non-null alternative of [schema] when it is a union (`anyOf` or `oneOf`) of one
 * alternative beside `null` with nothing beside the union but annotations; null for any other schema.
 */
private fun loneNonNullAlternative(
    schema: Map<String, Any?>,
    defs: Map<String, Any?>,
    source: String,
    path: String,
): Pair<String, Map<String, Any?>>? {
    val keyword = SchemaCompatibility.ALTERNATIVES.singleOrNull { it in schema } ?: return null
    if (!schema.keys.all { it == keyword || SchemaShapes.annotates(it) }) return null
    val alternatives = requireList(schema, keyword, source, path) ?: return null
    val nonNull = alternatives.filterNot { types(resolve(it, defs, source = source, path = path)) == setOf(NULL) }
    if (nonNull.size != 1 || alternatives.size == 1) return null
    return keyword to resolve(nonNull.single(), defs, source = source, path = path)
}

/** The description of a union alternative added in [compareAlternatives] / [compareProduced]. */
internal const val ALTERNATIVE_ADDED = "alternative added"

/**
 * `anyOf` / `oneOf`: each baseline alternative needs a current one that accepts it without a breaking change;
 * a current alternative that none of the baseline's matches is added. A schema without the keyword is a single
 * alternative accepting anything.
 */
@Suppress("LongParameterList") // Path, both sides, union keyword, logical query path, and null-narrowing flag.
internal fun Comparison.compareAlternatives(
    path: String,
    old: Map<String, Any?>,
    new: Map<String, Any?>,
    keyword: String,
    queryPath: String?,
    nullRefused: Boolean,
) {
    if (keyword !in old && keyword !in new) return
    val oldAlternatives = requireList(old, keyword, schemas.baselineSource, path) ?: listOf(true)
    val newAlternatives = requireList(new, keyword, schemas.currentSource, path) ?: listOf(true)
    // The comparison of [old] to [new] at [at]; the pairs compared around it stay compared, so a recursive alternative
    // ends instead of looping. A rollout break does not keep an alternative from matching. The changes of the one
    // matched and its rollout breaks are reported at its index.
    val attempt = { at: String, old: Any?, new: Any? ->
        schemas.Comparison(
            direction,
            commandBody,
            comparing.toMutableSet(),
            rewriteRevision,
            event,
            scheduled,
            enclosingOwner,
        ).also { it.compare(at, old, new, queryPath) }
    }
    if (direction == SchemaDirection.OUTPUT) {
        val paired = if (queryPath != null) sameSubtypes(old, oldAlternatives, new, newAlternatives) else null
        compareProduced("$path.$keyword", keyword == ONE_OF, oldAlternatives, newAlternatives, paired, attempt)
        return
    }
    // Before the pairing, so that a damaged alternative of the baseline is known as the baseline's.
    val tried = oldAlternatives.map { alternative ->
        newAlternatives.mapIndexed { at, candidate -> attempt("$path.$keyword[$at]", alternative, candidate) }
    }
    val now by lazy { sameSubtypes(old, oldAlternatives, new, newAlternatives) }
    val (matched, unmatchedOld) = matchInputAlternatives(path, keyword, oldAlternatives, tried, now, nullRefused)
    if (direction == SchemaDirection.STORED && keyword in old && keyword in new) {
        compareSubtypeLoss(path, keyword, old, new, unmatchedOld)
    }
    (newAlternatives.indices - matched.keys).forEach { additive("$path.$keyword[$it]", ALTERNATIVE_ADDED) }
    if (keyword == ONE_OF) {
        compareExclusive(path, newAlternatives, newAlternatives.indices.filter { matched[it] != true })
    }
}

@Suppress("LongParameterList")
private fun Comparison.matchInputAlternatives(
    path: String,
    keyword: String,
    oldAlternatives: List<*>,
    tried: List<List<Comparison>>,
    now: List<Int>,
    nullRefused: Boolean,
): Pair<Map<Int, Boolean>, List<Int>> {
    val matched = mutableMapOf<Int, Boolean>()
    val unmatchedOld = mutableListOf<Int>()
    tried.forEachIndexed { index, attempts ->
        val own = attempts.getOrNull(now[index])
        val match = matching(attempts, own)
        if (match == null) {
            unmatchedOld += index
            unmatchedAlternative("$path.$keyword[$index]", oldAlternatives[index], attempts, own, nullRefused)
            own?.let { lostNames.merge(it.lostNames) }
        } else {
            // Unchanged only when every old alternative it matched is.
            matched.merge(attempts.indexOf(match), match.unchanged, Boolean::and)
            changes += match.changes.filterNot { it in changes }
            rollouts += match.rollouts
            lostNames.merge(match.lostNames)
        }
    }
    return matched to unmatchedOld
}

private fun Comparison.unmatchedAlternative(
    at: String,
    alternative: Any?,
    attempts: List<Comparison>,
    own: Comparison?,
    nullRefused: Boolean,
) {
    // A stored value a current alternative still reads, a name it lost aside, reads (#8431).
    val read = direction == SchemaDirection.STORED &&
        attempts.any { tried -> tried.changes.none { it.kind == ChangeKind.UNREADABLE } }
    val isNull = nullRefused && admitsNull(at, alternative, schemas.baselineDefs, schemas.baselineSource)
    val description = keepingNull("alternative no longer accepted", isNull)
    if (read) breaking(at, description) else refused(at, description)
    // What is warned of, as the fields it gained or narrowed that stored snapshots stay behind on, is named too (#10332).
    changes += own?.changes.orEmpty().filter { it.isWarned && it !in changes }
    rollouts += own?.rollouts.orEmpty().filter { it.isWarned && it !in rollouts }
}

/**
 * Where each of [oldAlternatives], [old]'s, stands in [newAlternatives], [new]'s, whatever fields its class gained and
 * lost, -1 for nowhere: at the one of its type id ([SubtypeIds.paired]), since the fields of a subtype its union alone
 * holds are written within the alternative and change its text, else at the one written as it was, which refers to its
 * class. The one subtype beside `null` stands at the one now there, as a type of one subtype compares; so does a class
 * with no type id, which the one subtype now there reads: what that loses is named, and what the class lost is kept.
 */
private fun Comparison.sameSubtypes(
    old: Map<String, Any?>,
    oldAlternatives: List<*>,
    new: Map<String, Any?>,
    newAlternatives: List<*>,
): List<Int> {
    val (before, after) = SubtypeIds.paired(old, schemas.baselineDefs, new, schemas.currentDefs)
    val loneOld = SubtypeIds.loneIndexOf(oldAlternatives, schemas.baselineDefs)
    return oldAlternatives.mapIndexed { index, alternative ->
        val sub = before.firstOrNull { it.at == index }
        val paired = when {
            sub != null -> after.firstOrNull { it.id == sub.id }?.at
            index == loneOld -> SubtypeIds.loneIndexOf(newAlternatives, schemas.currentDefs)
            else -> null
        }
        paired ?: newAlternatives.indexOf(alternative)
    }
}

/**
 * Which of [attempts], a baseline's alternative compared with each current one, accepts its values: an unchanged one
 * first, then the first that breaks nothing (of `[number, integer]`, `integer` is matched with `integer`, not with
 * `number`, which accepts it too, #6880), else its [own] ([sameSubtypes]), when its class breaks only by changes
 * naming the snapshot rewrite revision ([namesRewrite]), or reads a stored value otherwise ([EventRead]): each
 * is named, breaking as it is, rather than the alternative reported as no longer accepted (#10332, #10798). Null for none.
 */
private fun matching(attempts: List<Comparison>, own: Comparison?): Comparison? {
    val accepting = attempts.filter { tried -> tried.changes.all { it.kind == ChangeKind.ADDITIVE } }
    return accepting.firstOrNull { it.unchanged } ?: accepting.firstOrNull() ?: own?.takeIf { tried ->
        tried.changes.any { it.pinned } ||
            tried.changes.all { it.kind == ChangeKind.ADDITIVE || it.namesRewrite }
    }
}

/**
 * An output's alternatives at [path]: each value a current alternative produces needs an old alternative that
 * accepts it, an unchanged one taken first. When a state's subtype ([paired]) has no accepting old alternative,
 * its paired baseline subtype's field-level changes are reported directly so sibling reader breaks are never hidden
 * behind a whole-subtype `alternative added` (#10798). Of a `oneOf` ([exclusive]) old clients refuse a value two old
 * alternatives accept (#6285), so the current alternative also needs each other old one it may share a value
 * with ([overlap]) to be [taken] whole by another current alternative, which the current `oneOf` then gives
 * that shared value to instead: removing or narrowing an alternative another overlaps breaks.
 */
@Suppress("LongParameterList") // Path, exclusivity, both alternative lists, subtype pairing, and comparison trial.
private fun Comparison.compareProduced(
    path: String,
    exclusive: Boolean,
    oldAlternatives: List<*>,
    newAlternatives: List<*>,
    paired: List<Int>?,
    attempt: (String, Any?, Any?) -> Comparison,
) {
    val matched = mutableSetOf<Int>()
    newAlternatives.forEachIndexed { index, alternative ->
        val at = "$path[$index]"
        val tried = oldAlternatives.map { old -> attempt(at, old, alternative).changes }
        val candidates = tried.indices.mapNotNull { old ->
            tried[old].takeIf { found -> found.all { it.kind == ChangeKind.ADDITIVE } }?.let { old to it }
        }
        val match = candidates.firstOrNull { (_, found) -> found.isEmpty() } ?: candidates.firstOrNull()
        val (matchedOld, matchedChanges) = match ?: paired?.indexOf(index)?.takeIf { it >= 0 }
            ?.let { it to tried[it] } ?: run {
            breaking(at, ALTERNATIVE_ADDED)
            return@forEachIndexed
        }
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
