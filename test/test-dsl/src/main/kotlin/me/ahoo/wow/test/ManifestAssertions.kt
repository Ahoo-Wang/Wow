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

package me.ahoo.wow.test

import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.kernel.AggregateModel
import tools.jackson.databind.JsonNode

/**
 * One `@QueryIndex` declaration read from an aggregate's compiled Manifest state schema (`x-wow-index`):
 * its [name], its logical [keys] in order, and the subset of keys after the leading one ordered [descending].
 *
 * Fields may be added in later releases: construct expected instances in tests with [of].
 */
class DeclaredQueryIndex internal constructor(
    val name: String,
    val keys: List<String>,
    val descending: Set<String> = emptySet(),
) {
    init {
        require(name.isNotBlank()) { "An index needs a non-blank name." }
        require(keys.isNotEmpty()) { "Index [$name] needs at least one key." }
        val leading = keys.first()
        val tail = keys.drop(1).toSet()
        descending.forEach { key ->
            require(key != leading) {
                "Index [$name] cannot order its leading key [$key] descending: " +
                    "the store reads an index in both directions."
            }
            require(key in tail) {
                "Index [$name] lists descending key [$key], which is not among its keys after the leading one."
            }
        }
    }

    override fun equals(other: Any?): Boolean =
        this === other || other is DeclaredQueryIndex &&
            name == other.name && keys == other.keys && descending == other.descending

    override fun hashCode(): Int = listOf(name, keys, descending).hashCode()

    override fun toString(): String = if (descending.isEmpty()) {
        "DeclaredQueryIndex(name=$name, keys=$keys)"
    } else {
        "DeclaredQueryIndex(name=$name, keys=$keys, descending=$descending)"
    }

    companion object {
        /** A [DeclaredQueryIndex] of the given fields; parameters added later come last, with a default. */
        @JvmStatic
        @JvmOverloads
        fun of(
            name: String,
            keys: List<String>,
            descending: Set<String> = emptySet(),
        ): DeclaredQueryIndex = DeclaredQueryIndex(name, keys.toList(), descending.toSet())
    }
}

/**
 * The `@QueryIndex` declarations written into the compiled Manifest state schema (`x-wow-index`) of [type] on
 * [classLoader]'s class path, in declaration order; empty when the aggregate declares no query indexes.
 *
 * Fails with [IllegalStateException] when no completed Manifest fragment on [classLoader] defines a state schema
 * for [type] (for example, when `generateWowManifestFragment` has not run or [type] is misspelled).
 */
fun queryIndexesOf(
    type: AggregateType,
    classLoader: ClassLoader = defaultClassLoader(),
): List<DeclaredQueryIndex> = queryIndexesOf(ClassPathSchemas.of(classLoader), type)

/**
 * The `@QueryIndex` declarations written into the compiled Manifest state schema (`x-wow-index`) of [aggregate] in
 * [context] on [classLoader]'s class path.
 */
fun queryIndexesOf(
    context: String,
    aggregate: String,
    classLoader: ClassLoader = defaultClassLoader(),
): List<DeclaredQueryIndex> = queryIndexesOf(AggregateType(context, aggregate), classLoader)

/**
 * The `@QueryIndex` declarations written into the compiled Manifest state schema (`x-wow-index`) of [model]'s
 * aggregate on [classLoader]'s class path.
 */
fun queryIndexesOf(
    model: AggregateModel<*>,
    classLoader: ClassLoader = defaultClassLoader(),
): List<DeclaredQueryIndex> = queryIndexesOf(model.type, classLoader)

/**
 * The ordered logical key lists of every `@QueryIndex` declared on [type]'s compiled Manifest state schema
 * (`x-wow-index`), for concise contract assertions such as
 * `queryIndexKeysOf(type).assert().containsExactlyInAnyOrder(...)`.
 */
fun queryIndexKeysOf(
    type: AggregateType,
    classLoader: ClassLoader = defaultClassLoader(),
): List<List<String>> = queryIndexesOf(type, classLoader).map { it.keys }

/**
 * The ordered logical key lists of every `@QueryIndex` declared on [aggregate] in [context]'s compiled Manifest
 * state schema (`x-wow-index`).
 */
fun queryIndexKeysOf(
    context: String,
    aggregate: String,
    classLoader: ClassLoader = defaultClassLoader(),
): List<List<String>> = queryIndexKeysOf(AggregateType(context, aggregate), classLoader)

/**
 * The ordered logical key lists of every `@QueryIndex` declared on [model]'s compiled Manifest state schema
 * (`x-wow-index`).
 */
fun queryIndexKeysOf(
    model: AggregateModel<*>,
    classLoader: ClassLoader = defaultClassLoader(),
): List<List<String>> = queryIndexKeysOf(model.type, classLoader)

/**
 * Asserts that [type]'s compiled Manifest state schema declares exactly the [expected] `@QueryIndex` key lists
 * (in any order, preserving multiplicity) and returns the full [DeclaredQueryIndex] entries.
 */
fun expectQueryIndexKeys(
    type: AggregateType,
    vararg expected: List<String>,
    classLoader: ClassLoader = defaultClassLoader(),
): List<DeclaredQueryIndex> {
    val declared = queryIndexesOf(type, classLoader)
    val actual = declared.map { it.keys }
    val expectedList = expected.toList()
    val missing = subtractMultiset(expectedList, actual)
    val unexpected = subtractMultiset(actual, expectedList)
    if (missing.isNotEmpty() || unexpected.isNotEmpty()) {
        throw AssertionError(
            buildString {
                append("Declared @QueryIndex keys of $type did not match.")
                if (missing.isNotEmpty()) append("\n  Missing: $missing")
                if (unexpected.isNotEmpty()) append("\n  Unexpected: $unexpected")
                append("\n  Actual: $actual")
            },
        )
    }
    return declared
}

/**
 * Asserts that [aggregate] in [context]'s compiled Manifest state schema declares exactly the [expected]
 * `@QueryIndex` key lists (in any order, preserving multiplicity) and returns the full [DeclaredQueryIndex] entries.
 */
fun expectQueryIndexKeys(
    context: String,
    aggregate: String,
    vararg expected: List<String>,
    classLoader: ClassLoader = defaultClassLoader(),
): List<DeclaredQueryIndex> = expectQueryIndexKeys(
    AggregateType(context, aggregate),
    *expected,
    classLoader = classLoader,
)

/**
 * Asserts that [model]'s compiled Manifest state schema declares exactly the [expected] `@QueryIndex` key lists
 * (in any order, preserving multiplicity) and returns the full [DeclaredQueryIndex] entries.
 */
fun expectQueryIndexKeys(
    model: AggregateModel<*>,
    vararg expected: List<String>,
    classLoader: ClassLoader = defaultClassLoader(),
): List<DeclaredQueryIndex> = expectQueryIndexKeys(model.type, *expected, classLoader = classLoader)

/**
 * The compiled state JSON Schema of [type] read from completed Manifest fragments on [classLoader]'s class path.
 *
 * Fails with [IllegalStateException] when no completed Manifest fragment on [classLoader] defines a state schema
 * for [type].
 */
fun stateSchemaOf(
    type: AggregateType,
    classLoader: ClassLoader = defaultClassLoader(),
): JsonNode = stateSchemaOf(ClassPathSchemas.of(classLoader), type)

/**
 * The compiled state JSON Schema of [aggregate] in [context] read from completed Manifest fragments on [classLoader].
 */
fun stateSchemaOf(
    context: String,
    aggregate: String,
    classLoader: ClassLoader = defaultClassLoader(),
): JsonNode = stateSchemaOf(AggregateType(context, aggregate), classLoader)

/**
 * The compiled state JSON Schema of [model]'s aggregate read from completed Manifest fragments on [classLoader].
 */
fun stateSchemaOf(
    model: AggregateModel<*>,
    classLoader: ClassLoader = defaultClassLoader(),
): JsonNode = stateSchemaOf(model.type, classLoader)

/**
 * The top-level property names declared on [type]'s compiled Manifest state JSON Schema on [classLoader]'s class path,
 * in schema declaration order; empty when the state schema declares no `properties` object.
 */
fun statePropertiesOf(
    type: AggregateType,
    classLoader: ClassLoader = defaultClassLoader(),
): Set<String> = statePropertiesOf(stateSchemaOf(type, classLoader))

/**
 * The top-level property names declared on [aggregate] in [context]'s compiled Manifest state JSON Schema.
 */
fun statePropertiesOf(
    context: String,
    aggregate: String,
    classLoader: ClassLoader = defaultClassLoader(),
): Set<String> = statePropertiesOf(AggregateType(context, aggregate), classLoader)

/**
 * The top-level property names declared on [model]'s compiled Manifest state JSON Schema.
 */
fun statePropertiesOf(
    model: AggregateModel<*>,
    classLoader: ClassLoader = defaultClassLoader(),
): Set<String> = statePropertiesOf(model.type, classLoader)

private const val INDEX_KEYWORD = "x-wow-index"

private fun defaultClassLoader(): ClassLoader =
    Thread.currentThread().contextClassLoader ?: DeclaredQueryIndex::class.java.classLoader

internal fun stateSchemaOf(schemas: ClassPathSchemas, type: AggregateType): JsonNode {
    val aggregateSchemas = schemas.forAggregate(type) ?: throw IllegalStateException(
        missingAggregateMessage(schemas, type),
    )
    val stateRef = aggregateSchemas.stateSchema
    return stateRef?.let(aggregateSchemas::definition) ?: throw IllegalStateException(
        "Manifest fragment for $type does not define a state schema (ref=$stateRef).",
    )
}

internal fun statePropertiesOf(stateSchema: JsonNode): Set<String> {
    val properties = stateSchema.get("properties")?.takeIf { it.isObject } ?: return emptySet()
    val names = LinkedHashSet<String>(properties.size())
    properties.properties().forEach { (name, _) -> names.add(name) }
    return names
}

internal fun queryIndexesOf(schemas: ClassPathSchemas, type: AggregateType): List<DeclaredQueryIndex> {
    val stateSchema = stateSchemaOf(schemas, type)
    val entries = stateSchema.get(INDEX_KEYWORD)?.takeUnless { it.isNull } ?: return emptyList()
    check(entries.isArray) { "$INDEX_KEYWORD of $type must be a JSON array." }
    return entries.values().map { entry -> parseQueryIndex(type, entry) }
}

private fun missingAggregateMessage(schemas: ClassPathSchemas, type: AggregateType): String {
    val discovered = schemas.aggregateTypes()
    if (discovered.isEmpty()) {
        return "No completed Manifest fragments were found on the class path while looking up $type. " +
            "Ensure generateWowManifestFragment has run and the fragment is on the test class path."
    }
    val names = discovered.map { it.toString() }.sorted().joinToString()
    return "No completed Manifest state schema for $type was found on the class path. Found: $names."
}

private fun parseQueryIndex(type: AggregateType, entry: JsonNode): DeclaredQueryIndex {
    check(entry.isObject) { "An entry of $INDEX_KEYWORD of $type must be a JSON object." }
    val nameNode = entry.get("name")
    val keysNode = entry.get("keys")
    check(nameNode != null && nameNode.isString && keysNode != null && keysNode.isArray) {
        "An entry of $INDEX_KEYWORD of $type needs a string name and a keys array."
    }
    val keys = keysNode.values().map { element ->
        check(element.isString) { "Every key of $INDEX_KEYWORD of $type must be a string." }
        element.asString()
    }
    val descendingNode = entry.get("descending")?.takeUnless { it.isNull }
    val descending = if (descendingNode == null) {
        emptySet()
    } else {
        check(descendingNode.isArray) { "descending of $INDEX_KEYWORD of $type must be a JSON array of strings." }
        val unique = LinkedHashSet<String>()
        descendingNode.forEach { element ->
            check(element.isString) { "Every descending key of $INDEX_KEYWORD of $type must be a string." }
            check(unique.add(element.asString())) {
                "descending of $INDEX_KEYWORD of $type repeats key [${element.asString()}]."
            }
        }
        unique
    }
    return DeclaredQueryIndex(nameNode.asString(), keys, descending)
}

private fun subtractMultiset(source: List<List<String>>, toRemove: List<List<String>>): List<List<String>> {
    val remaining = toRemove.groupingBy { it }.eachCount().toMutableMap()
    return buildList {
        source.forEach { item ->
            val count = remaining[item] ?: 0
            if (count > 0) {
                remaining[item] = count - 1
            } else {
                add(item)
            }
        }
    }
}
