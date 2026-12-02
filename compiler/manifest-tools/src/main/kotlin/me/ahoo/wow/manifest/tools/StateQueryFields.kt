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
import me.ahoo.wow.spi.json.StateJson
import tools.jackson.databind.JavaType
import tools.jackson.databind.jsonFormatVisitors.JsonFormatVisitorWrapper
import tools.jackson.databind.jsonFormatVisitors.JsonObjectFormatVisitor
import tools.jackson.databind.ser.AnyGetterWriter
import tools.jackson.databind.ser.PropertyWriter

/**
 * The compiler's query constants of a state, `<State>Properties`, held to the state's schema (#7704). The compiler
 * writes them as the domain compiles, before its classes exist, from Jackson's marks as it reads them; the schema is
 * what Jackson writes, asked with the classes loaded. A constant whose path the schema does not hold names a path every
 * query refuses, so the fragment's completion fails, naming the state, the constant and the path, and what an author
 * changes: the mark, on the property or its getter, where the compiler reads it. Where the path is the place of its
 * class's any-getter as Wow's JSON writes it, the any-getter is the cause, declared in a shape the compiler reads
 * otherwise than Jackson (#7779): the failure names it, and says how to declare it so that the compiler reads it.
 *
 * A path with no constant passes: the build would be refused for what works, by a reading the author cannot correct (a
 * mix-in, a naming strategy of the mapper), and a query names such a path by its text. A state whose module generated
 * no constants (its class loader holds no `<State>Properties`) passes too.
 */
internal object StateQueryFields {
    private const val QUERY_FIELD = "me.ahoo.wow.api.query.QueryField"
    private const val PATH = "getPath"
    private const val SUFFIX = "Properties"

    /** A constant of a state whose path its schema does not hold: [text] names it, and [anyGetter] the cause. */
    data class Unqueryable(val text: String, val anyGetter: Boolean)

    /**
     * The constants of each state of [manifest] whose path its schema does not hold, each by its state, its object's
     * simple name, the constant and the path, and the any-getter whose place the path is; the objects and the states
     * loaded from [classLoader].
     */
    fun problems(manifest: Manifest, classLoader: ClassLoader): List<Unqueryable> =
        manifest.contexts.flatMap { it.aggregates }.map { it.state.schema }.distinct().flatMap { schema ->
            val state = Manifest.schemaKey(schema)
            val constants = constantsOf(state, classLoader) ?: return@flatMap emptyList()
            val paths = StateFields.of(schema, manifest.defs).mapTo(HashSet()) { it.path }
            constants.filterNot { (_, path) -> path in paths }.map { (constant, path) ->
                val text = "$state: ${objectName(state)}.$constant names $path"
                when (val owner = anyGetterOwner(Class.forName(state, false, classLoader), path)) {
                    null -> Unqueryable(text, anyGetter = false)
                    else -> Unqueryable("$text, the place of the entries of ${owner.simpleName}'s any-getter", true)
                }
            }
        }

    /** The failure of [problems]: each constant, and what to change. */
    fun problem(problems: List<Unqueryable>): String {
        val remedies = listOfNotNull(
            IGNORE_REMEDY.takeIf { problems.any { !it.anyGetter } },
            ANY_GETTER_REMEDY.takeIf { problems.any { it.anyGetter } },
        )
        return "Query fields of states that name paths their state's schema does not hold: " +
            "${problems.joinToString("; ") { it.text }}. Jackson writes no such path, so every query naming the " +
            "constant is refused: ${remedies.joinToString("; ")}."
    }

    private const val IGNORE_REMEDY = "mark the property @JsonIgnore where the compiler reads the mark, on the " +
        "property or its getter, and the compiler generates no constant for it"

    private const val ANY_GETTER_REMEDY = "where a path is the place of its class's any-getter, Wow's JSON writes the " +
        "any-getter's entries there and no key of the property, and the compiler read the any-getter otherwise: " +
        "declare it with @JsonAnyGetter directly on the property's getter (@get:JsonAnyGetter), or directly on a " +
        "function named as no property, which the compiler reads as Jackson does, and it generates no constant for it"

    /**
     * The class whose any-getter's entries take the place of the last segment of [path] (`state.<name>...`) in what
     * Wow's JSON writes of [state]: the path walked from [state] through the properties it writes, into the content of
     * a collection or a reference; null when that segment is no any-getter's place, or a segment before it names no
     * property written.
     */
    private fun anyGetterOwner(state: Class<*>, path: String): Class<*>? {
        val segments = path.split('.').drop(1)
        var type = StateJson.mapper.constructType(state)
        segments.dropLast(1).forEach { segment ->
            type = writersOf(type).firstOrNull { it !is AnyGetterWriter && it.name == segment }?.type ?: return null
            while (type.isContainerType || type.isReferenceType) {
                type = type.contentType
            }
        }
        return type.rawClass.takeIf { _ ->
            writersOf(type).any { it is AnyGetterWriter && it.name == segments.last() }
        }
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
