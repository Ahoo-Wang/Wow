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

import me.ahoo.wow.manifest.Manifest
import me.ahoo.wow.manifest.QueryFieldNames
import me.ahoo.wow.spi.json.StateJson
import tools.jackson.databind.JavaType
import tools.jackson.databind.jsonFormatVisitors.JsonAnyFormatVisitor
import tools.jackson.databind.jsonFormatVisitors.JsonArrayFormatVisitor
import tools.jackson.databind.jsonFormatVisitors.JsonBooleanFormatVisitor
import tools.jackson.databind.jsonFormatVisitors.JsonFormatVisitorWrapper
import tools.jackson.databind.jsonFormatVisitors.JsonIntegerFormatVisitor
import tools.jackson.databind.jsonFormatVisitors.JsonMapFormatVisitor
import tools.jackson.databind.jsonFormatVisitors.JsonNumberFormatVisitor
import tools.jackson.databind.jsonFormatVisitors.JsonObjectFormatVisitor
import tools.jackson.databind.jsonFormatVisitors.JsonStringFormatVisitor
import tools.jackson.databind.ser.AnyGetterWriter
import tools.jackson.databind.ser.PropertyWriter

/**
 * The compiler's query constants of a state, `<State>Properties`, held to the state's schema (#7704). The compiler
 * writes them as the domain compiles, before its classes exist, from what it reads of the classes and of Jackson's
 * marks, ending a path where it cannot tell (contract shapes design §4.3); the schema is what Jackson writes, asked
 * with the classes loaded. A constant whose path the schema does not hold names a path every query refuses, so the
 * fragment's completion fails, naming the state, the constant and the path, why Wow's JSON writes no such path, and
 * what an author changes for that cause, saying what each change does to the JSON:
 *
 * - a class on the path that Wow's JSON writes as no object of its properties (a string, a map, any value, ...): the
 *   module names it a query leaf, `wow { queryLeaves }`, which changes nothing Wow's JSON writes or reads;
 * - a property it writes under another name: the name, where the compiler reads it, which changes nothing written;
 * - a property it does not write: `@JsonIgnore` where the compiler reads the mark, which changes nothing written, and
 *   says when Jackson reads the property, which it then no longer does;
 * - the place of its class's any-getter as Wow's JSON writes it, declared in a shape the compiler reads otherwise
 *   than Jackson (#7779): how to declare it so that the compiler reads it;
 * - a path Wow's JSON writes that the schema does not describe: the class the schema's last path is of, a query leaf.
 *
 * A path with no constant passes: the build would be refused for what works, by a reading the author cannot correct (a
 * mix-in, a naming strategy of the mapper), and a query names such a path by its text. A state whose module generated
 * no constants (its class loader holds no `<State>Properties`) passes too.
 */
internal object StateQueryFields {
    private const val QUERY_FIELD = "me.ahoo.wow.api.query.QueryField"
    private const val PATH = "getPath"
    private const val SUFFIX = "Properties"

    /** A constant of a state whose path its schema does not hold: [text] names it and why, [remedy] what to change. */
    data class Unqueryable(val text: String, val remedy: String)

    /**
     * The constants of each state of [manifest] whose path its schema does not hold, each by its state, its object's
     * simple name, the constant and the path, with why and what to change; the objects and the states loaded from
     * [classLoader].
     */
    fun problems(manifest: Manifest, classLoader: ClassLoader): List<Unqueryable> =
        manifest.contexts.flatMap { it.aggregates }.map { it.state.schema }.distinct().flatMap { schema ->
            val state = Manifest.schemaKey(schema)
            val constants = constantsOf(state, classLoader) ?: return@flatMap emptyList()
            val paths = StateFields.of(schema, manifest.defs).mapTo(HashSet()) { it.path }
            constants.filterNot { (_, path) -> path in paths }.map { (constant, path) ->
                val cause = Walk(Class.forName(state, false, classLoader)).causeOf(path, paths)
                Unqueryable("$state: ${objectName(state)}.$constant names $path, ${cause.first}", cause.second)
            }
        }

    /** The failure of [problems]: each constant and why, and what to change, each remedy once. */
    fun problem(problems: List<Unqueryable>): String =
        "Query fields of states that name paths their state's schema does not hold: " +
            "${problems.joinToString("; ") { it.text }}. Jackson writes no such path, so every query naming the " +
            "constant is refused: ${problems.map { it.remedy }.distinct().joinToString("; ")}."

    /** The causes of the constants of [state] whose paths its schema does not hold. */
    private class Walk(val state: Class<*>) {
        /**
         * Why Wow's JSON writes no [path] (`state.<name>...`) of the state whose schema holds [paths], and what to
         * change: the path walked from the state through the properties Wow's JSON writes, into the content of a
         * collection, an array or a reference, to the first segment it writes otherwise.
         */
        fun causeOf(path: String, paths: Set<String>): Pair<String, String> {
            val segments = path.split('.').drop(1)
            var type = StateJson.mapper.constructType(state)
            var at = QueryFieldNames.STATE
            // The class at the last path the schema holds, the state's at first.
            var held = state
            segments.forEach { segment ->
                val writers = writersOf(type)
                if (writers.isEmpty()) {
                    return "below $at, which Wow's JSON writes as ${formatOf(type)}, of ${type.rawClass.name}" to
                        leafRemedy(type.rawClass)
                }
                val writer = writers.firstOrNull { it.name == segment }
                if (writer == null) {
                    val renamed = writers.firstOrNull { it !is AnyGetterWriter && segment in memberNames(it) }
                    return if (renamed != null) {
                        "a property Wow's JSON writes as ${renamed.name}" to
                            renameRemedy(type.rawClass, segment, renamed.name)
                    } else {
                        "a property Wow's JSON does not write" to ignoreRemedy(type, segment)
                    }
                }
                if (writer is AnyGetterWriter) {
                    return "the place of the entries of ${type.rawClass.simpleName}'s any-getter" to ANY_GETTER_REMEDY
                }
                at = "$at.$segment"
                type = writer.type
                while (type.isCollectionLikeType || type.isArrayType || type.isReferenceType) {
                    type = type.contentType
                }
                if (at in paths) held = type.rawClass
            }
            return "which Wow's JSON writes but the state's schema does not describe" to leafRemedy(held)
        }

        /**
         * Name [type]'s property [name] as Wow's JSON [writes] it, where the compiler reads a name, which changes
         * nothing it writes or reads, or end the paths at [type].
         */
        private fun renameRemedy(type: Class<*>, name: String, writes: String): String =
            "name ${type.name}'s property $name @JsonProperty(\"$writes\") where the compiler reads a name, on the " +
                "property, its getter or its constructor parameter, which changes nothing Wow's JSON writes or " +
                "reads, or ${leafRemedy(type)}"

        /**
         * End the paths at [type]: name it a query leaf, which changes nothing Wow's JSON writes or reads, and leaves
         * the state, when it is [type], no constant of its own.
         */
        private fun leafRemedy(type: Class<*>): String {
            val state = if (type == state) "which leaves the state no constant of its own and " else "which "
            return "end the paths at ${type.name} with wow { queryLeaves.add(\"${type.name}\") }, ${state}changes " +
                "nothing Wow's JSON writes or reads"
        }

        /**
         * Mark [type]'s property [name], which Wow's JSON does not write, `@JsonIgnore`: nothing written changes, and
         * what is read only when Jackson reads the property, which the remedy then says; or end the paths at [type].
         */
        private fun ignoreRemedy(type: JavaType, name: String): String {
            val read = StateJson.mapper.deserializationConfig().let { config ->
                val introspector = config.classIntrospectorInstance()
                introspector.introspectForDeserialization(type, introspector.introspectClassAnnotations(type))
                    .findProperties().any { it.name == name && it.couldDeserialize() }
            }
            val reads = if (read) {
                ", though Jackson, which reads it today, then reads it no more"
            } else {
                " or reads, as it reads none either"
            }
            return "mark ${type.rawClass.name}'s property $name @JsonIgnore where the compiler reads the mark, on " +
                "the property or its getter, which changes nothing Wow's JSON writes$reads, or " +
                leafRemedy(type.rawClass)
        }
    }

    private const val ANY_GETTER_REMEDY = "where a path is the place of its class's any-getter, Wow's JSON writes the " +
        "any-getter's entries there and no key of the property, and the compiler read the any-getter otherwise: " +
        "declare it with @JsonAnyGetter directly on the property's getter (@get:JsonAnyGetter), or directly on a " +
        "function named as no property, which the compiler reads as Jackson does, and it generates no constant for it"

    /** The names a property's member goes by in the source: a field's, a getter's own and its bean name. */
    private fun memberNames(writer: PropertyWriter): Set<String> {
        val name = writer.member?.name ?: return emptySet()
        val bean = BEAN_PREFIXES.firstNotNullOfOrNull { prefix ->
            name.removePrefix(prefix).takeIf { name.startsWith(prefix) && it.isNotEmpty() }
                ?.replaceFirstChar(Char::lowercaseChar)
        }
        return setOfNotNull(name, bean)
    }

    private val BEAN_PREFIXES = listOf("get", "is")

    /** What Wow's JSON writes a value of [type] as, by the format it reports: a string, a map, any value, ... */
    private fun formatOf(type: JavaType): String {
        var format = "no object of its properties"
        StateJson.mapper.acceptJsonFormatVisitor(
            type,
            object : JsonFormatVisitorWrapper.Base() {
                override fun expectObjectFormat(type: JavaType): JsonObjectFormatVisitor? {
                    format = "an object its own serializer writes"
                    return null
                }

                override fun expectArrayFormat(type: JavaType): JsonArrayFormatVisitor? {
                    format = "an array"
                    return null
                }

                override fun expectStringFormat(type: JavaType): JsonStringFormatVisitor? {
                    format = "a string"
                    return null
                }

                override fun expectNumberFormat(type: JavaType): JsonNumberFormatVisitor? {
                    format = "a number"
                    return null
                }

                override fun expectIntegerFormat(type: JavaType): JsonIntegerFormatVisitor? {
                    format = "an integer"
                    return null
                }

                override fun expectBooleanFormat(type: JavaType): JsonBooleanFormatVisitor? {
                    format = "a boolean"
                    return null
                }

                override fun expectMapFormat(type: JavaType): JsonMapFormatVisitor? {
                    format = "a map"
                    return null
                }

                override fun expectAnyFormat(type: JavaType): JsonAnyFormatVisitor? {
                    format = "any JSON value"
                    return null
                }
            },
        )
        return format
    }

    /** The writers of the properties Wow's JSON writes of [type] as an object, its any-getter's among them. */
    private fun writersOf(type: JavaType): List<PropertyWriter> {
        val writers = mutableListOf<PropertyWriter>()
        StateJson.mapper.acceptJsonFormatVisitor(
            type,
            object : JsonFormatVisitorWrapper.Base() {
                override fun expectObjectFormat(type: JavaType): JsonObjectFormatVisitor? {
                    context.findValueSerializer(type).properties().forEach { writers += it }
                    return null
                }
            },
        )
        return writers
    }

    /**
     * The constants of the compiled `<State>Properties` of the state class [state] (a binary name), by name to path;
     * null when [classLoader] holds none.
     */
    private fun constantsOf(state: String, classLoader: ClassLoader): List<Pair<String, String>>? {
        val type = try {
            Class.forName(qualifiedObjectName(state), true, classLoader)
        } catch (_: ClassNotFoundException) {
            return null
        }
        val instance = type.getField("INSTANCE").get(null)
        return type.declaredFields.filter { it.type.name == QUERY_FIELD }.map { field ->
            field.isAccessible = true
            field.name to field.type.getMethod(PATH).invoke(field.get(instance)) as String
        }
    }

    /** The binary name of [state]'s `<State>Properties`: in its package, its simple names joined, then `Properties`. */
    private fun qualifiedObjectName(state: String): String {
        val dot = state.lastIndexOf('.')
        val packagePrefix = if (dot < 0) "" else state.substring(0, dot + 1)
        return packagePrefix + objectName(state)
    }

    /** The simple name of [state]'s `<State>Properties`, as the compiler names it: `Outer$Inner` is `OuterInnerProperties`. */
    private fun objectName(state: String): String = state.substringAfterLast('.').replace("$", "") + SUFFIX
}
