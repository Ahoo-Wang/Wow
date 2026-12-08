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

package me.ahoo.wow.manifest.tools

import me.ahoo.wow.manifest.SchemaDialect
import me.ahoo.wow.manifest.SchemaDialect.Role
import me.ahoo.wow.manifest.SensitiveSchemas
import me.ahoo.wow.manifest.tools.SchemaShapes.ADDITIONAL_PROPERTIES
import me.ahoo.wow.manifest.tools.SchemaShapes.ALL_OF
import me.ahoo.wow.manifest.tools.SchemaShapes.CONST
import me.ahoo.wow.manifest.tools.SchemaShapes.ENUM
import me.ahoo.wow.manifest.tools.SchemaShapes.FALSE
import me.ahoo.wow.manifest.tools.SchemaShapes.FORMAT
import me.ahoo.wow.manifest.tools.SchemaShapes.ITEMS
import me.ahoo.wow.manifest.tools.SchemaShapes.LOWER_BOUNDS
import me.ahoo.wow.manifest.tools.SchemaShapes.NULL
import me.ahoo.wow.manifest.tools.SchemaShapes.ONE_OF
import me.ahoo.wow.manifest.tools.SchemaShapes.PREFIX_ITEMS
import me.ahoo.wow.manifest.tools.SchemaShapes.PROPERTIES
import me.ahoo.wow.manifest.tools.SchemaShapes.REF
import me.ahoo.wow.manifest.tools.SchemaShapes.REQUIRED
import me.ahoo.wow.manifest.tools.SchemaShapes.TYPE
import me.ahoo.wow.manifest.tools.SchemaShapes.UPPER_BOUNDS
import me.ahoo.wow.manifest.tools.SchemaShapes.additionalPairOf
import me.ahoo.wow.manifest.tools.SchemaShapes.aliases
import me.ahoo.wow.manifest.tools.SchemaShapes.covers
import me.ahoo.wow.manifest.tools.SchemaShapes.discriminators
import me.ahoo.wow.manifest.tools.SchemaShapes.effectiveTypes
import me.ahoo.wow.manifest.tools.SchemaShapes.hasUnwrappedMember
import me.ahoo.wow.manifest.tools.SchemaShapes.isReadOnly
import me.ahoo.wow.manifest.tools.SchemaShapes.objectProperties
import me.ahoo.wow.manifest.tools.SchemaShapes.objectRequired
import me.ahoo.wow.manifest.tools.SchemaShapes.ownOrObjectTypes
import me.ahoo.wow.manifest.tools.SchemaShapes.refKey
import me.ahoo.wow.manifest.tools.SchemaShapes.refers
import me.ahoo.wow.manifest.tools.SchemaShapes.requireList
import me.ahoo.wow.manifest.tools.SchemaShapes.residualMembers
import me.ahoo.wow.manifest.tools.SchemaShapes.resolve

/**
 * Compares the JSON Schemas of a baseline Manifest ([baselineDefs]) with the current ones ([currentDefs]), following
 * `$ref`s into each side's `$defs`, so a type whose class was renamed but whose shape was kept is no change.
 *
 * The table is an [input][SchemaDirection.INPUT]'s, a schema old clients send. An [output][SchemaDirection.OUTPUT]'s,
 * a schema old clients read, mirrors it: what accepts more breaks it and what accepts less does not, and an optional
 * field removed is additive. A [stored][SchemaDirection.STORED] one's, the service's own records, is an input's but for
 * the bounds, `pattern` and `multipleOf`, which are additive whichever way they move, and but that what refuses a
 * value a stored record holds is [unreadable][ChangeKind.UNREADABLE] rather than breaking: Wow's JSON does not read
 * that record into the class (#8431). A name the class no longer has is not refused, since Wow's JSON ignores it: a
 * field removed or an object closed stays breaking, for the readers.
 *
 * | Change | Kind |
 * | --- | --- |
 * | a property removed | breaking |
 * | a state property renamed, its query path kept by `x-wow-alias` (its JSON name is the new one) | breaking |
 * | a required property added, or an optional one made required | breaking |
 * | an optional property added, or a required one made optional | additive |
 * | a command body's optional property added whose schema admits no `null`, at any depth | breaking |
 * | a `readOnly` property added (a computed property: written, never read back) | additive |
 * | a `readOnly` property made a field the schema requires / a required field made `readOnly` | breaking / additive |
 * | a type narrowed (`["string","null"]` to `"string"`, `number` to `integer`, any to a type) | breaking |
 * | a type widened | additive |
 * | an enum value removed, or an enum imposed | breaking |
 * | an enum value added, or the enum lifted | additive |
 * | an alternative of `anyOf` / `oneOf` no current alternative accepts | breaking |
 * | an alternative added | additive |
 * | an input's or a stored record's alternative changed, still taking the old one's values: each change at its index | as the change is |
 * | an alternative of `oneOf` added or widened that may accept a value another accepts | breaking |
 * | an alternative of `oneOf` added whose required discriminator no other alternative's values hold | additive |
 * | an output's alternative of `oneOf` removed or narrowed that another overlaps, so a value both took is produced | breaking |
 * | a member of `allOf` changed, added or removed (object `allOf` parts are compared as the object's properties) | as the change is / breaking / additive |
 * | additional properties no longer accepted / now accepted (absent is closed on an object naming `x-wow-class` or `properties`) | breaking / additive |
 * | an `x-wow-alias` path removed / added | breaking / additive |
 * | a query semantics keyword (`x-wow-sensitive`, `x-wow-mask`, `x-wow-temporal`, …) changed | breaking |
 * | a lower bound (`minLength`, `minItems`, `minProperties`, `minimum`, `exclusiveMinimum`) raised / lowered | breaking / additive |
 * | an upper bound (`maxLength`, `maxItems`, `maxProperties`, `maximum`, `exclusiveMaximum`) lowered / raised | breaking / additive |
 * | a number's range narrowed / widened ([WireTypes.rangeOf]: its `format`, else a `Double`'s or any integer's; a `Short`'s, a `Byte`'s, a `Year`'s or an unsigned number's by its `x-wow-class`) | breaking / additive |
 * | a number's range changed to one neither holds the other of | breaking |
 * | a number's range spelt another way (`number` and `number` of `format: double`) | none |
 * | any other validation keyword (`format`, `pattern`, …) changed | breaking |
 * | a validation keyword, a bound included, added / removed | breaking / additive |
 *
 * One rule decides each row: a change that refuses a value the old schema accepted (narrowed) breaks what is read, an
 * input and a stored record; a change that allows a value the old schema did not (widened) breaks what is written,
 * an output. A number is a range ([WireTypes.holds]): `int64` to `int32` (a `Long` to an `Int`) refuses a number old
 * clients sent, and `int32` to `int64` produces one an `Int` reader cannot hold; two ranges neither of which holds the
 * other break both ways, as a `Double` and a `BigDecimal` do (a `Double`'s `NaN` is written as a string no
 * `BigDecimal` reads, and a `Double` rounds a decimal's digits), and as an `integer` and a `number` of no format do. A value of `oneOf` must match exactly one alternative, so
 * an alternative added or widened that shares a JSON type with another (an `integer` is a `number`) may make a value
 * old clients sent match two, refused: breaking for what is read, unless a property both require holds values that
 * cannot coincide, a discriminator (`kind: {"const": "wallet"}` beside `"card"`), so a discriminated `oneOf` may grow.
 * `anyOf` takes a value any alternative accepts.
 *
 * What is required depends on who reads. A reader, an input or a stored record read back, never requires a `readOnly`
 * property, whatever `required` lists: it is a computed property, which Wow's JSON writes and reads nothing into, so a
 * body or a record without it reads. A writer's promise, an output, is `required` as it stands: the property is always
 * written. A `readOnly` property removed is still a property removed: a reader that refuses an unknown property, a
 * command's body's, refuses the value an old client hands back.
 *
 * A command's body that travels between nodes is read twice: by the node that admits it, which reads it into the
 * command's class and writes that object on, a default nobody gave among it, and by the node that decides it, which
 * refuses a property its class lacks and takes only an unknown `null` as absent. During a rollout the second may run
 * the release before. So, in a command's body ([compare]'s `commandBody`) and every value type it reaches, a property
 * added that is neither required nor `readOnly` and whose schema admits no `null` (`Int = 0`) breaks until every node
 * runs the release, and a required one added says so too. What the schema cannot tell is a nullable property whose
 * default is not `null` (`Int? = 0`): its schema is that of `Int? = null`, the remedy, so it is not reported. A
 * route's request and a state's or an event's schema are no command's body.
 *
 * Annotations (`description`, `title`, `default`, …), `x-wow-index` and `x-wow-text` are not contract and are
 * ignored: what a field can be searched by is the capability descriptor's, which a store's mapping decides as much as
 * the marker. So is `x-wow-class`, the class a value is written from, as a keyword (a class renamed with its shape
 * kept is no change): it decides only the range of a number written in a format that holds more than it reads, a
 * `Short`'s, a `Byte`'s or a `Year`'s (an `int32`), or an unsigned number's (the narrowest signed format that holds
 * it) ([WireTypes.rangeOf]), which the ranges compare. So is `uniqueItems`, which says the class is a
 * set: a reader takes the array either way, and the writer never repeats an item.
 */
/** A property's write-only mark removed, to its readers: recorded beside their breaks (`AggregateCompatibility`). */
internal const val WRITE_ONLY_REMOVED = "field no longer write-only: its readers get it"

/**
 * Which way a schema's values flow: an [INPUT] is what old clients send, such as a command or a
 * route's request, so it may only accept more; an [OUTPUT] is what old clients read, such as a route's response, so it
 * may only produce less: a type widened, an enum value added, a field made optional or an alternative added breaks
 * it, and a required field added or an optional one removed does not. A [STORED] schema is what the service's own
 * records were written with, an event's or a state's, which it reads back: an input for the structure, but no stored
 * record is checked against a constraint (a bound, a `pattern`, a `multipleOf`), so a constraint changed either way
 * is additive there; whether it breaks is its readers' to say, an [OUTPUT]'s. What it refuses of a stored record is
 * [ChangeKind.UNREADABLE], what its caller decides for a state (a cache, replayed) and an event's raised revision (read
 * through its upgrades). An [INPUT] and a [STORED] schema are read,
 * so neither requires a `readOnly` property; an [OUTPUT] requires what `required` lists.
 */
enum class SchemaDirection { INPUT, OUTPUT, STORED }

internal class SchemaCompatibility(
    val baselineDefs: Map<String, Any?>,
    val currentDefs: Map<String, Any?>,
    private val baselineSource: String = "baseline",
    private val currentSource: String = "current",
) {
    /**
     * The changes from the schema [baseline] refers to to the one [current] refers to, at [path]. With [queryRoot],
     * the schema is an aggregate state: its properties are query fields at `state.<name>`, and a property whose
     * `x-wow-alias` keeps a removed one's path is that one renamed, which breaks whoever reads the JSON. With
     * [commandBody], it is a command's body, which a node of the release before reads during a rollout.
     */
    fun compare(
        path: String,
        baseline: String,
        current: String,
        queryRoot: Boolean = false,
        direction: SchemaDirection = SchemaDirection.INPUT,
        commandBody: Boolean = false,
    ): List<ManifestChange> {
        val comparison = Comparison(direction, commandBody)
        comparison.compare(path, refSchema(baseline), refSchema(current), if (queryRoot) STATE else null)
        return comparison.reported
    }

    /**
     * The changes from the inline schema [baseline] to [current] at [path], each `$ref` followed into its side's
     * `$defs`: a route's body or answer, a reference or an array of one, compared item by item.
     */
    fun compareInline(
        path: String,
        baseline: Map<String, Any?>,
        current: Map<String, Any?>,
        direction: SchemaDirection,
    ): List<ManifestChange> {
        val comparison = Comparison(direction, commandBody = false)
        comparison.compare(path, baseline, current, null)
        return comparison.reported
    }

    private fun refSchema(ref: String): Map<String, Any?> = mapOf(REF to ref)

    /**
     * One comparison in [direction], of a command's body and the value types it reaches when [commandBody]. [comparing]
     * holds the pairs of references being compared, each as written (a nullable reference is another pair than the
     * bare one), so a recursive type ends the comparison instead of looping; a trial of one alternative starts with the
     * pairs its enclosing comparison holds.
     */
    private inner class Comparison(
        private val direction: SchemaDirection,
        private val commandBody: Boolean,
        private val comparing: MutableSet<Pair<Any?, Any?>> = mutableSetOf(),
    ) {
        val changes = mutableListOf<ManifestChange>()

        /**
         * The properties added to a command's body that break a rollout ([rollout]): kept apart from [changes], so an
         * alternative is matched by its other changes, and the ones of the alternative matched are reported.
         */
        val rollouts = mutableListOf<ManifestChange>()

        /** What this comparison reports: its [changes], then its [rollouts]. */
        val reported: List<ManifestChange> get() = changes + rollouts.distinct()

        /** Whether this comparison found nothing. */
        val unchanged: Boolean get() = changes.isEmpty() && rollouts.isEmpty()

        /**
         * A change that accepts fewer values: breaking for an input, which old clients send; additive for an output, and
         * for stored records when it is a [constraint], which no stored record is checked against; else [refused].
         */
        private fun narrowed(path: String, description: String, constraint: Boolean = false) =
            if (direction == SchemaDirection.OUTPUT || constraint && direction == SchemaDirection.STORED) {
                additive(path, description)
            } else {
                refused(path, description)
            }

        /**
         * A value the old schema accepted that the new one refuses, in what is read: breaking for an input; for a
         * stored record ([SchemaDirection.STORED]), unreadable, since Wow's JSON refuses to read a stored value of
         * that shape into the class, or reads it as another value (a number rounded) (#8431). A name the class no
         * longer has is not one: Wow's JSON ignores an unknown property at every level (`WowJson`), so a field removed
         * or an object closed is its readers' break alone.
         */
        private fun refused(path: String, description: String) =
            if (direction == SchemaDirection.STORED) unreadable(path, description) else breaking(path, description)

        /** A change that accepts more values: additive for an input; breaking for an output, which old clients read. */
        private fun widened(path: String, description: String) =
            if (direction == SchemaDirection.OUTPUT) breaking(path, description) else additive(path, description)

        private fun breaking(path: String, description: String) {
            changes += ManifestChange(ChangeKind.BREAKING, path, description)
        }

        private fun additive(path: String, description: String) {
            changes += ManifestChange(ChangeKind.ADDITIVE, path, description)
        }

        private fun unreadable(path: String, description: String) {
            changes += ManifestChange(ChangeKind.UNREADABLE, path, description)
        }

        /** [queryPath] is the logical query path of the schema (`state.address`), when it is a state's field. */
        fun compare(path: String, baseline: Any?, current: Any?, queryPath: String?) {
            val pair = if (refers(baseline) && refers(current)) baseline to current else null
            if (pair != null && !comparing.add(pair)) return
            val old = resolve(baseline, baselineDefs, source = baselineSource, path = path)
            val new = resolve(current, currentDefs, source = currentSource, path = path)
            if (old === FALSE || new === FALSE) {
                compareFalse(path, old, new)
            } else {
                compareTypes(path, old, new)
                compareParsed(path, old, new)
                compareNumbers(path, old, new)
                compareEnums(path, old, new)
                compareProperties(path, old, new, queryPath)
                comparePrefixItems(path, old, new)
                if (ITEMS in old || ITEMS in new) compare("$path[]", old[ITEMS] ?: true, new[ITEMS] ?: true, null)
                additionalPairOf(old, new, baselineDefs, currentDefs, baselineSource, currentSource, path)
                    ?.let { (o, n) -> compare("$path{}", o, n, null) }
                ALTERNATIVES.forEach { compareAlternatives(path, old, new, it) }
                compareMembers(path, old, new, queryPath)
                compareKeywords(path, old, new)
            }
            if (pair != null) comparing.remove(pair)
        }

        private fun compareFalse(path: String, old: Map<String, Any?>, new: Map<String, Any?>) {
            if (old === new) return
            when {
                new !== FALSE -> widened(path, "values accepted")
                // An object's other names closed: a stored record's are ignored when read, the readers' lost.
                path.endsWith("{}") && direction == SchemaDirection.STORED ->
                    breaking(path, "no value accepted any more")
                else -> narrowed(path, "no value accepted any more")
            }
        }

        private fun compareTypes(path: String, old: Map<String, Any?>, new: Map<String, Any?>) {
            val oldTypes = ownOrObjectTypes(old, baselineDefs, baselineSource, path)
            val newTypes = ownOrObjectTypes(new, currentDefs, currentSource, path)
            when {
                oldTypes == newTypes -> Unit
                newTypes == null -> widened(path, "type widened from ${oldTypes.orEmpty().sorted()} to any")
                oldTypes == null -> narrowed(path, "type narrowed from any to ${newTypes.sorted()}")
                oldTypes.any { !covers(newTypes, it) } ->
                    if (direction == SchemaDirection.OUTPUT && newTypes.any { !covers(oldTypes, it) }) {
                        breaking(path, "type changed from ${oldTypes.sorted()} to ${newTypes.sorted()}")
                    } else {
                        narrowed(path, "type narrowed from ${oldTypes.sorted()} to ${newTypes.sorted()}")
                    }

                newTypes.any { !covers(oldTypes, it) } ->
                    widened(path, "type widened from ${oldTypes.sorted()} to ${newTypes.sorted()}")
            }
        }

        /**
         * A stored string now read into another platform class than the one it was written from (#8431): a
         * `LocalDateTime`, a `ZoneId` or a `Locale` is written as a plain string whose class only `x-wow-class` names
         * ([WireTypes.parsedOf]), so a `String` turned `LocalDateTime`, or an `OffsetDateTime` turned `LocalDateTime`,
         * changes no type and no format a reader compares, while Wow's JSON refuses to parse a stored value the new
         * class does not take. A class a format names is read as that format's values, whichever class wrote them (an
         * `OffsetDateTime` and an `Instant` alike), and a format changed or imposed is reported as such
         * ([compareKeywords]).
         */
        private fun compareParsed(path: String, old: Map<String, Any?>, new: Map<String, Any?>) {
            if (direction != SchemaDirection.STORED || !isString(old, baselineDefs, baselineSource, path)) return
            if (!isString(new, currentDefs, currentSource, path)) return
            val read = WireTypes.parsedOf(new) ?: return
            val written = WireTypes.parsedOf(old)
            if (read == written || new[WireTypes.FORMAT] != null) return
            unreadable(path, "read as $read, where ${written ?: "a string"} was written")
        }

        private fun isString(schema: Map<String, Any?>, defs: Map<String, Any?>, source: String, path: String) =
            ownOrObjectTypes(schema, defs, source, path)?.minus("null") == setOf("string")

        private fun compareEnums(path: String, old: Map<String, Any?>, new: Map<String, Any?>) {
            val oldValues = requireList(old, ENUM, baselineSource, path)
            val newValues = requireList(new, ENUM, currentSource, path)
            when {
                oldValues == null && newValues == null -> Unit
                oldValues == null -> narrowed(path, "values restricted to the enum $newValues")
                newValues == null -> widened(path, "enum lifted")
                else -> {
                    (oldValues - newValues.toSet()).forEach { narrowed(path, "enum value $it removed") }
                    (newValues - oldValues.toSet()).forEach { widened(path, "enum value $it added") }
                }
            }
        }

        private fun compareProperties(path: String, old: Map<String, Any?>, new: Map<String, Any?>, queryPath: String?) {
            val oldProperties = objectProperties(old, baselineDefs, baselineSource, path)
            val newProperties = objectProperties(new, currentDefs, currentSource, path)
            val oldRequired = requiredOf(old, oldProperties, baselineDefs, baselineSource, path)
            val newRequired = requiredOf(new, newProperties, currentDefs, currentSource, path)
            val unwrapped = hasUnwrappedMember(old, baselineDefs, source = baselineSource, path = path)
            val renamedTo = mutableSetOf<String>()
            oldProperties.forEach { (name, schema) ->
                val fieldQueryPath = queryPath?.let { "$it.$name" }
                val target = target(name, fieldQueryPath, newProperties, path)
                if (target == null) {
                    // An output's optional field was never sure to be there: a reader already does without it.
                    if (direction == SchemaDirection.OUTPUT && name !in oldRequired) {
                        additive("$path.$name", "optional field removed")
                    } else {
                        breaking("$path.$name", "field removed")
                    }
                    return@forEach
                }
                if (target != name) {
                    renamedTo += target
                    // The alias is a query's: the stored and published JSON carries the new name alone.
                    breaking(
                        "$path.$name",
                        "field renamed to $target (its query alias keeps queries by $fieldQueryPath, not the name the " +
                            "JSON carries)",
                    )
                }
                val targetPath = "$path.$target"
                if (target in newRequired && name !in oldRequired) narrowed(targetPath, "field made required")
                if (target !in newRequired && name in oldRequired) widened(targetPath, "field made optional")
                // A property write-only on both sides is never given to a reader: below it, its readers compare nothing.
                if (compareWriteOnly(targetPath, schema, newProperties[target])) return@forEach
                compareAliases(targetPath, schema, newProperties[target])
                compare(targetPath, schema, newProperties[target], queryPath?.let { "$it.$target" })
            }
            (newProperties.keys - oldProperties.keys - renamedTo).forEach { name ->
                added("$path.$name", newProperties[name], name in newRequired, unwrapped)
            }
        }

        /** A [property] added at [path], [required] or not ([rollout]), beside an [unwrapped] member or not. */
        private fun added(path: String, property: Any?, required: Boolean, unwrapped: Boolean) = when {
            !required -> rollout(path, property, unwrapped)
            commandBody -> narrowed(path, "required field added: $REQUIRED_ROLLOUT")
            else -> narrowed(path, "required field added")
        }

        /**
         * A property's write-only mark, resolved through its references and parts ([SensitiveSchemas.writeOnly]), to its
         * readers ([SchemaDirection.OUTPUT]): no node answers or publishes a write-only property (#7711), so the mark
         * added removes the property for them, and removed adds it. A client sends it either way, and the service reads
         * its own records back with it, so an input and a stored record see no change. A baseline recorded before the
         * generator wrote the mark (#7596) reads as the mark added: the schemas do not tell the two apart. Whether the
         * property is write-only on both sides, its readers then comparing nothing below it.
         */
        private fun compareWriteOnly(path: String, old: Any?, new: Any?): Boolean {
            if (direction != SchemaDirection.OUTPUT) return false
            val was = SensitiveSchemas.writeOnly(old, baselineDefs)
            val now = SensitiveSchemas.writeOnly(new, currentDefs)
            if (now && !was) breaking(path, "field made write-only: its readers no longer get it")
            if (was && !now) additive(path, WRITE_ONLY_REMOVED)
            return was && now
        }

        /** The properties [schema] requires (excluding `readOnly` when reading). */
        private fun requiredOf(
            schema: Map<String, Any?>,
            properties: Map<String, Any?>,
            defs: Map<String, Any?>,
            source: String,
            path: String,
        ): Set<String> {
            val required = objectRequired(schema, defs, source, path)
            if (direction == SchemaDirection.OUTPUT) return required
            return required.filterTo(
                mutableSetOf()
            ) { !isReadOnly(properties[it], defs, source = source, path = "$path.$it") }
        }

        /** Optional [property] added at [path]: breaks command-body rollouts when [unwrapped] (#7793) or non-null (#7534). */
        private fun rollout(path: String, property: Any?, unwrapped: Boolean) {
            if (commandBody && !isReadOnly(property, currentDefs, source = currentSource, path = path)) {
                when {
                    unwrapped -> rollouts += ManifestChange(ChangeKind.BREAKING, path, UNWRAPPED_ROLLOUT)
                    !admitsNull(
                        path,
                        property
                    ) -> rollouts += ManifestChange(ChangeKind.BREAKING, path, DEFAULTED_ROLLOUT)
                    else -> additive(path, "optional field added")
                }
            } else {
                additive(path, "optional field added")
            }
        }

        /**
         * Whether [schema], as written in the current definitions, accepts `null`: each keyword that limits a value's
         * type does (its `$ref`'s definition, its `type`, `enum` and `const`, one alternative of `anyOf` / `oneOf`,
         * every member of `allOf`); a schema that limits none takes any value. It is read as written, not [resolve]d:
         * a nullable reference to an enumeration (`anyOf: [{"type": "null"}, {"$ref": …}]`) accepts `null`, which the
         * enumeration's own values do not list. [seen] holds the definitions on the way, so a recursive one ends.
         */
        private fun admitsNull(path: String, schema: Any?, seen: Set<String> = emptySet()): Boolean {
            val written = schema as? Map<*, *> ?: return schema != false
            val key = refKey(written)
            val type = written[TYPE]
            return (key == null || key !in seen && admitsNull(path, currentDefs[key] ?: true, seen + key)) &&
                (type == null || type == NULL || type is List<*> && NULL in type) &&
                requireList(written, ENUM, currentSource, path)?.contains(null) != false &&
                (CONST !in written || written[CONST] == null) &&
                ALTERNATIVES.all {
                    requireList(written, it, currentSource, path)?.any { member -> admitsNull(path, member, seen) } != false
                } &&
                requireList(written, ALL_OF, currentSource, path).orEmpty().all { admitsNull(path, it, seen) }
        }

        /** The current property [name] became: itself, or the one whose `x-wow-alias` keeps its [queryPath]. */
        private fun target(
            name: String,
            queryPath: String?,
            properties: Map<String, Any?>,
            path: String
        ): String? = when {
            name in properties -> name
            queryPath == null -> null
            else -> properties.entries.firstOrNull { (propName, propSchema) ->
                queryPath in aliases(propSchema, currentSource, "$path.$propName")
            }?.key
        }

        private fun compareAliases(path: String, old: Any?, new: Any?) {
            val oldAliases = aliases(old, baselineSource, path)
            val newAliases = aliases(new, currentSource, path)
            (oldAliases - newAliases.toSet()).forEach { breaking(path, "query alias $it removed") }
            (newAliases - oldAliases.toSet()).forEach { additive(path, "query alias $it added") }
        }

        /**
         * Tuple positions (`prefixItems`), compared position by position through `$ref`s as `items` is; beyond the
         * shorter prefix, a side's `items` schema (defaulting to `true`) governs the position.
         */
        private fun comparePrefixItems(path: String, old: Map<String, Any?>, new: Map<String, Any?>) {
            if (PREFIX_ITEMS !in old && PREFIX_ITEMS !in new) return
            val oldPrefix = requireList(old, PREFIX_ITEMS, baselineSource, path) ?: emptyList<Any?>()
            val newPrefix = requireList(new, PREFIX_ITEMS, currentSource, path) ?: emptyList<Any?>()
            val oldTail = old[ITEMS] ?: true
            val newTail = new[ITEMS] ?: true
            for (index in 0 until maxOf(oldPrefix.size, newPrefix.size)) {
                val oldPosition = if (index < oldPrefix.size) oldPrefix[index] else oldTail
                val newPosition = if (index < newPrefix.size) newPrefix[index] else newTail
                compare("$path[$index]", oldPosition, newPosition, null)
            }
        }

        /**
         * `anyOf` / `oneOf`: each baseline alternative needs a current one that accepts it without a breaking change;
         * a current alternative that none of the baseline's matches is added. A schema without the keyword is a single
         * alternative accepting anything.
         */
        private fun compareAlternatives(path: String, old: Map<String, Any?>, new: Map<String, Any?>, keyword: String) {
            if (keyword !in old && keyword !in new) return
            val oldAlternatives = requireList(old, keyword, baselineSource, path) ?: listOf(true)
            val newAlternatives = requireList(new, keyword, currentSource, path) ?: listOf(true)
            // The comparison of [old] to [new] at [at], null when it breaks; the pairs compared around it stay compared,
            // so a recursive alternative ends instead of looping. A rollout break does not keep an alternative from
            // matching. The changes of the one matched, none breaking, and its rollout breaks are reported at its index.
            val attempt = { at: String, old: Any?, new: Any? ->
                Comparison(direction, commandBody, comparing.toMutableSet()).also { it.compare(at, old, new, null) }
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
                }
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
         * An output's alternatives at [path]: each value a current alternative produces needs an old alternative that
         * accepts it, an unchanged one taken first. Of a `oneOf` ([exclusive]) old clients refuse a value two old
         * alternatives accept (#6285), so the current alternative also needs each other old one it may share a value
         * with ([overlap]) to be [taken] whole by another current alternative, which the current `oneOf` then gives
         * that shared value to instead: removing or narrowing an alternative another overlaps breaks.
         */
        private fun compareProduced(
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
                        baselineDefs,
                        baselineSource,
                        "$path[$old]",
                        alternative,
                        currentDefs,
                        currentSource,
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
        private fun taken(path: String, old: Any?, new: Any?): Boolean {
            val trial = Comparison(SchemaDirection.INPUT, commandBody = false, comparing.toMutableSet())
            trial.compare(path, old, new, null)
            return trial.changes.none { it.kind == ChangeKind.BREAKING }
        }

        /**
         * A value of `oneOf` matches exactly one of its [alternatives]: each one [grown] (added, or accepting more) that
         * may accept a value another one accepts breaks a value old clients sent, which now matches both. Two
         * alternatives are told apart by their JSON types, or by a property both require whose values cannot coincide
         * (a subtype's discriminator, `kind: {"const": "card"}` against `"bank"`); any other difference is not proven.
         */
        private fun compareExclusive(path: String, alternatives: List<*>, grown: List<Int>) {
            grown.forEach { index ->
                alternatives.indices.filter { it != index && (it !in grown || it > index) }
                    .filter {
                        overlap(
                            alternatives[index],
                            currentDefs,
                            currentSource,
                            "$path.$ONE_OF[$index]",
                            alternatives[it],
                            currentDefs,
                            currentSource,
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

        /** Non-property `allOf` constraints compared member by member (object properties are merged in [compareProperties]). */
        private fun compareMembers(path: String, old: Map<String, Any?>, new: Map<String, Any?>, queryPath: String?) {
            if (ALL_OF !in old && ALL_OF !in new) return
            val oldMembers = residualMembers(old, baselineDefs, baselineSource, path)
            val newMembers = residualMembers(new, currentDefs, currentSource, path)
            oldMembers.zip(newMembers).forEachIndexed { index, (oldMember, newMember) ->
                compare("$path.$ALL_OF[$index]", oldMember, newMember, queryPath)
            }
            newMembers.indices.drop(oldMembers.size).forEach { narrowed("$path.$ALL_OF[$it]", "member added") }
            oldMembers.indices.drop(newMembers.size).forEach { widened("$path.$ALL_OF[$it]", "member removed") }
        }

        /** The keywords no other rule reads: query semantics must not change; a validation keyword may only go. */
        private fun compareKeywords(path: String, old: Map<String, Any?>, new: Map<String, Any?>) {
            (old.keys + new.keys).filter { it !in HANDLED && it !in IGNORED }.sorted().forEach { keyword ->
                val oldValue = old[keyword]
                val newValue = new[keyword]
                when {
                    oldValue == newValue -> Unit
                    // A number's range, which its format is part of, where [compareNumbers] compares one.
                    keyword == FORMAT && comparesRange(old, new) &&
                        listOfNotNull(oldValue, newValue).all(WireTypes::isNumeric) -> Unit
                    keyword in QUERY_SEMANTICS -> breaking(path, "$keyword changed from $oldValue to $newValue")
                    newValue == null -> widened(path, "$keyword $oldValue lifted")
                    oldValue == null -> narrowed(path, "$keyword $newValue imposed", keyword in CONSTRAINTS)
                    else -> compareBound(path, keyword, oldValue, newValue)
                }
            }
        }

        /**
         * The range of the numbers of [old] and [new], when either describes numbers and the other numbers too or any
         * value ([WireTypes.rangeOf]: the class each reads back as, its format, its type); one range under two
         * spellings is no change. It breaks when its reader does not hold every value its writer writes
         * ([WireTypes.holds]), and says what the reader loses ([WireTypes.lossOf]): an input's and a stored record's
         * reader is the new schema, reading what the old one took; an output's readers are the old schema's.
         */
        private fun compareNumbers(path: String, old: Map<String, Any?>, new: Map<String, Any?>) {
            if (!comparesRange(old, new)) return
            val oldRange = WireTypes.rangeOf(old)
            val newRange = WireTypes.rangeOf(new)
            if (oldRange == newRange) return
            val description = "range changed from ${WireTypes.describe(old)} to ${WireTypes.describe(new)}"
            val (reader, writer) = if (direction == SchemaDirection.OUTPUT) oldRange to newRange else newRange to oldRange
            if (WireTypes.holds(reader, writer)) {
                additive(path, description)
            } else {
                refused(path, "$description: ${WireTypes.lossOf(reader, writer)}")
            }
        }

        /**
         * Whether [compareNumbers] compares the range of [old] and [new]: one describes numbers, and the other numbers
         * too or any value. A numeric format on another value, a string's `int64`, is a validation keyword as any other.
         */
        private fun comparesRange(old: Map<String, Any?>, new: Map<String, Any?>): Boolean =
            listOf(old, new).any(WireTypes::isNumber) &&
                listOf(old, new).all { WireTypes.isNumber(it) || isAnyValue(it) }

        /** Whether [schema] takes any value: it says nothing of a value's shape (a type, a reference, an enum…). */
        private fun isAnyValue(schema: Map<String, Any?>): Boolean = SHAPES.none { it in schema }

        /**
         * A bound moved: a lower one raised, or an upper one lowered, accepts fewer values (the Jakarta constraints of a
         * command's field, which old clients send); the other way, more. Any other keyword changed is breaking.
         */
        private fun compareBound(path: String, keyword: String, oldValue: Any, newValue: Any) {
            val old = (oldValue as? Number)?.toString()?.toBigDecimalOrNull()
            val new = (newValue as? Number)?.toString()?.toBigDecimalOrNull()
            val lower = keyword in LOWER_BOUNDS
            val bound = lower || keyword in UPPER_BOUNDS
            if (!bound || old == null || new == null) {
                val description = "$keyword changed from $oldValue to $newValue"
                if (direction == SchemaDirection.STORED && keyword in CONSTRAINTS) {
                    additive(path, description)
                } else {
                    refused(path, description)
                }
            } else if (old.compareTo(new) == 0) {
                // The same bound, written as another number (1 and 1.0).
                return
            } else if ((new > old) == lower) {
                narrowed(path, "$keyword ${if (lower) "raised" else "lowered"} from $oldValue to $newValue", true)
            } else {
                widened(path, "$keyword ${if (lower) "lowered" else "raised"} from $oldValue to $newValue")
            }
        }
    }

    internal companion object {
        const val STATE = "state"

        /** An optional property added to a command's body that a node always writes ([Comparison.rollout]). */
        const val DEFAULTED_ROLLOUT = "field added with a default that is not null: a node of the earlier release " +
            "refuses a command a newer node admitted, which carries the default, as an unknown property " +
            "(wow.command.malformed) until every node runs this release; declare it nullable with no default but " +
            "null (Int? = null), and a later release, once every node reads it, may give it a default (Int? = 0)"

        /** An optional property added beside an unwrapped member of a command's body ([Comparison.rollout]). */
        const val UNWRAPPED_ROLLOUT = "field added beside a @JsonUnwrapped member: a node of the earlier release " +
            "whose class is read through its constructor refuses even an unknown null there " +
            "(wow.command.malformed) until every node runs this release; wait for the next major, drop " +
            "@JsonUnwrapped in an earlier release, or record the break with -Pwow.manifest.allowBreaking if the " +
            "class is not read through its constructor"

        /** What a required property added to a command's body breaks besides an old client's body without it. */
        const val REQUIRED_ROLLOUT = "a node of the earlier release also refuses a command a newer node admitted, " +
            "which carries it, as an unknown property (wow.command.malformed) until every node runs this release"

        val ALTERNATIVES = SchemaDialect.keywords(Role.ALTERNATIVE)

        /** The keywords that say what a value is: a schema with none of them takes any value. */
        val SHAPES = setOf(
            REF, TYPE, ENUM, CONST, PROPERTIES, ITEMS, PREFIX_ITEMS, ADDITIONAL_PROPERTIES, ALL_OF,
        ) + ALTERNATIVES

        val HANDLED = setOf(
            REF, TYPE, ENUM, PROPERTIES, REQUIRED, ITEMS, PREFIX_ITEMS, ADDITIONAL_PROPERTIES, ALL_OF,
            QueryKeywords.ALIAS_KEYWORD,
        ) + ALTERNATIVES
        val IGNORED: Set<String> = SchemaShapes.IGNORED

        /** Constraints checked on write, never on stored reads ([SchemaDirection.STORED]); `format` is not among them. */
        val CONSTRAINTS = LOWER_BOUNDS + UPPER_BOUNDS + SchemaDialect.keywords(Role.CONSTRAINT)

        val QUERY_SEMANTICS = SchemaDialect.keywords(Role.WOW_VALUE).toSet()
    }
}
