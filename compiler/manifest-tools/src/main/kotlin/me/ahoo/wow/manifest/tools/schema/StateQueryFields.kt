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

import me.ahoo.wow.manifest.Manifest
import me.ahoo.wow.manifest.QueryFieldNames
import me.ahoo.wow.manifest.schemaClassName
import me.ahoo.wow.manifest.tools.codegen.StateFields
import me.ahoo.wow.spi.json.StateJson
import tools.jackson.databind.JavaType
import tools.jackson.databind.SerializationContext
import tools.jackson.databind.ValueSerializer
import tools.jackson.databind.introspect.AnnotatedField
import tools.jackson.databind.introspect.AnnotatedMember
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
import tools.jackson.databind.ser.BeanPropertyWriter
import tools.jackson.databind.ser.PropertyWriter

/**
 * The compiler's query constants of a state, `<State>Properties`, held to the state's schema (#7704). The compiler
 * writes them as the domain compiles, before its classes exist, from what it reads of the classes and of Jackson's
 * marks, ending a path where it cannot tell; the schema is what Jackson writes, asked
 * with the classes loaded. A constant whose path the schema does not hold names a path every query refuses, so the
 * fragment's completion fails, naming the state, the constant and the path, why Wow's JSON writes no such path, and
 * what an author changes for that cause, saying what each change does to the JSON:
 *
 * - a class on the path that Wow's JSON writes as no object of its properties (a string, a map, any value, ...): the
 *   module names it a query leaf, `wow { queryLeaves }`, which changes nothing Wow's JSON writes or reads;
 * - a property whose own serializer, which a property's annotation or a module chose, is not its class's, with a path
 *   below it: the module names the property a query leaf (`<class>#<property>`), which keeps its constant;
 * - a property it writes unwrapped, its properties among its owner's: the owner, a query leaf;
 * - a property it writes under another name: the name, where the compiler reads it, which changes nothing written;
 * - a property it does not write: where Jackson reads it, to have Wow's JSON write it, since a snapshot holds no
 *   other value (#9143), else `@JsonIgnore` where the compiler reads the mark, which changes nothing written or read;
 *   or the owner, a query leaf;
 * - a name no member of the class goes by, which the compiler read where Jackson does not: the class, a query leaf;
 * - the place of its class's any-getter as Wow's JSON writes it, declared in a shape the compiler reads otherwise
 *   than Jackson (#7779): how to declare it so that the compiler reads it;
 * - a path Wow's JSON writes that the schema does not describe: the class the schema's last path is of, a query leaf.
 *
 * A remedy names a class by its binary name, as `wow { queryLeaves }` keys it, a nested class's `$` written `\$`, as a
 * Kotlin or a Groovy build script reads a string.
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
            val state = schemaClassName(schema, manifest.defs) ?: return@flatMap emptyList()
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
         * collection, an array or a reference, to the first segment it writes otherwise. A property's value is
         * walked as its own serializer writes it, where a property's annotation or a module chose one that is not its
         * class's: a path below it ends there.
         */
        fun causeOf(path: String, paths: Set<String>): Pair<String, String> {
            val segments = path.split('.').drop(1)
            var type = StateJson.mapper.constructType(state)
            var at = QueryFieldNames.STATE
            // The class at the last path the schema holds, the state's at first.
            var held = state
            segments.forEachIndexed { index, segment ->
                val writers = writersOf(type)
                if (writers.isEmpty()) {
                    return "below $at, which Wow's JSON writes as ${formatOf(type)}, of ${type.rawClass.name}" to
                        leafRemedy(type.rawClass)
                }
                val written = writers.firstOrNull { it.writer.name == segment } ?: return unwritten(type, segment, writers)
                val writer = written.writer
                if (writer is AnyGetterWriter) {
                    return "the place of the entries of ${type.rawClass.simpleName}'s any-getter" to ANY_GETTER_REMEDY
                }
                if ((writer as? BeanPropertyWriter)?.isUnwrapping == true) {
                    return "a property Wow's JSON writes unwrapped, its properties among ${type.rawClass.name}'s " +
                        "and no key of its own" to leafRemedy(type.rawClass)
                }
                at = "$at.$segment"
                val owner = type.rawClass
                type = contentOf(writer.type)
                val own = written.serializer
                if (own != null && index < segments.lastIndex && writersOf(type).isNotEmpty()) {
                    return "below $at, which Wow's JSON writes by the property's own serializer, " +
                        "${own.javaClass.name}, not as ${type.rawClass.name} writes its properties" to
                        propertyLeafRemedy(writer, owner)
                }
                if (at in paths) held = type.rawClass
            }
            return "which Wow's JSON writes but the state's schema does not describe" to leafRemedy(held)
        }

        /**
         * Why Wow's JSON writes no property [segment] of [type], whose [writers] write none of that name: one it
         * writes under another name, one it does not write, or a name no member of the class goes by.
         */
        private fun unwritten(type: JavaType, segment: String, writers: List<Written>): Pair<String, String> {
            val renamed = writers.map { it.writer }.firstOrNull { it !is AnyGetterWriter && segment in memberNames(it) }
            return when {
                renamed != null ->
                    "a property Wow's JSON writes as ${renamed.name}" to
                        renameRemedy(type.rawClass, renamed.member?.declaringClass, segment, renamed.name)
                !hasMember(type.rawClass, segment) ->
                    "a name no property of ${type.rawClass.name} goes by, which Wow's JSON does not write" to
                        leafRemedy(type.rawClass)
                else -> "a property Wow's JSON does not write" to ignoreRemedy(type, segment)
            }
        }

        /**
         * Name [type]'s property [name] as Wow's JSON [writes] it, where the compiler reads a name, which changes
         * nothing it writes or reads, or end the paths at [type]. A property [type] inherits is named where its
         * [declaring] class declares it, which applies wherever that class is written, and not on [type]'s
         * constructor parameter, a name the compiler does not read there.
         */
        private fun renameRemedy(type: Class<*>, declaring: Class<*>?, name: String, writes: String): String {
            val mark = "name ${(declaring ?: type).name}'s property $name @JsonProperty(\"$writes\") where the " +
                "compiler reads a name, on the property"
            val places = if (declaring == null || declaring == type) {
                "$mark, its getter or its constructor parameter, which changes nothing Wow's JSON writes or reads"
            } else {
                "$mark or its getter, which applies wherever ${declaring.name} is written"
            }
            return "$places, or ${leafRemedy(type)}"
        }

        /**
         * End the paths at [type]: name it a query leaf, which changes nothing Wow's JSON writes or reads, and leaves
         * the state, when it is [type], no constant of its own.
         */
        private fun leafRemedy(type: Class<*>): String {
            val state = if (type == state) "which leaves the state no constant of its own and " else "which "
            return "end the paths at ${type.name} with wow { queryLeaves.add(\"${scripted(type.name)}\") }, " +
                "${state}changes nothing Wow's JSON writes or reads"
        }

        /**
         * For [type]'s property [name], which Wow's JSON does not write: when Jackson reads it, have Wow's JSON write
         * it, since a state's snapshot holds no value it does not write and a decide function would read the default
         * (#9143); else mark it `@JsonIgnore` where the compiler reads the mark, which changes nothing written or read.
         * Or end the paths at [type].
         */
        private fun ignoreRemedy(type: JavaType, name: String): String {
            // The description lists a property the class's @JsonIgnoreProperties drops, which Jackson reads no more.
            val read = StateJson.mapper.deserializationConfig().let { config ->
                val introspector = config.classIntrospectorInstance()
                val annotated = introspector.introspectClassAnnotations(type)
                val ignored = config.getDefaultPropertyIgnorals(type.rawClass, annotated)
                    .findIgnoredForDeserialization()
                name !in ignored && introspector.introspectForDeserialization(type, annotated)
                    .findProperties().any { it.name == name && it.couldDeserialize() }
            }
            val declaring = declaringOf(type.rawClass, name)
            val inherited = declaring != type.rawClass
            val owner = declaring.name
            val applies = if (inherited) {
                "which applies wherever $owner is written"
            } else {
                "which changes nothing Wow's JSON writes or reads"
            }
            val mark = if (read) {
                "have Wow's JSON write $owner's property $name, which it reads, under that name: a state's snapshot " +
                    "holds no value Wow's JSON does not write, so a decide function would read its default (a secret " +
                    "stays written and @Sensitive masks it where it is read)"
            } else {
                "mark $owner's property $name @JsonIgnore where the compiler reads the mark, on the property or its " +
                    "getter, $applies, as it reads none either"
            }
            return "$mark, or ${leafRemedy(type.rawClass)}"
        }
    }

    /**
     * End the paths below the property [writer] writes of [owner]: name it a query leaf, keyed by the class that
     * declares it and the name it is declared under ([declaredName]), which keeps its constant and changes nothing
     * Wow's JSON writes or reads.
     */
    private fun propertyLeafRemedy(writer: PropertyWriter, owner: Class<*>): String {
        val member: AnnotatedMember? = writer.member
        val key = "${(member?.declaringClass ?: owner).name}#${member?.let(::declaredName) ?: writer.name}"
        return "end the paths at $key with wow { queryLeaves.add(\"${scripted(key)}\") }, which keeps its constant " +
            "and changes nothing Wow's JSON writes or reads"
    }

    /** [text] in a build script's string, Kotlin's or Groovy's: a `$`, which would start a template, escaped. */
    private fun scripted(text: String): String = text.replace("$", "\\$")

    /** The content of [type] a path continues into: a collection's, an array's or a reference's, at any depth. */
    private fun contentOf(type: JavaType): JavaType {
        var content = type
        while (content.isCollectionLikeType || content.isArrayType || content.isReferenceType) {
            content = content.contentType
        }
        return content
    }

    /**
     * Whether [type] has a member named [name], as Kotlin and Java compile a property: a field of the name, or an
     * accessor of it (`getName`, `isName`, `setName`, or `name` itself, a record's), its own or inherited.
     */
    private fun hasMember(type: Class<*>, name: String): Boolean = membersOf(type, name).any()

    /** The class of [type]'s hierarchy that declares its member [name] ([hasMember]), the nearest; [type] for none. */
    private fun declaringOf(type: Class<*>, name: String): Class<*> =
        membersOf(type, name).firstOrNull()?.declaringClass ?: type

    /** [type]'s members named as [name]'s field or accessors, its own first, then each superclass's and interface's. */
    private fun membersOf(type: Class<*>, name: String): Sequence<java.lang.reflect.Member> {
        val capital = name.replaceFirstChar(Char::uppercaseChar)
        val accessors = setOf("get$capital", "is$capital", "set$capital", name)
        return generateSequence(type) { it.superclass }.flatMap { declared ->
            declared.declaredFields.filter { it.name == name }.asSequence() +
                declared.declaredMethods.filter { it.name in accessors }.asSequence()
        } + type.methods.filter { it.name in accessors }.asSequence()
    }

    /**
     * The name the property of [member] is declared under, as `wow { queryLeaves }` keys it: the field's, else, of a
     * Kotlin class, the getter's own name where Kotlin keeps it (a property `isPrimary`), else its bean name.
     */
    private fun declaredName(member: AnnotatedMember): String {
        val name = member.name
        val kotlin = member.declaringClass.isAnnotationPresent(Metadata::class.java)
        return when {
            member is AnnotatedField -> name
            kotlin && name.length > 2 && name.startsWith("is") && name[2].isUpperCase() -> name
            else -> beanName(name) ?: name
        }
    }

    private const val ANY_GETTER_REMEDY = "where a path is the place of its class's any-getter, Wow's JSON writes the " +
        "any-getter's entries there and no key of the property, and the compiler read the any-getter otherwise: " +
        "declare it with @JsonAnyGetter directly on the property's getter (@get:JsonAnyGetter), or directly on a " +
        "function named as no property, which the compiler reads as Jackson does, and it generates no constant for it"

    /** The names a property's member goes by in the source: a field's, a getter's own and its bean name. */
    private fun memberNames(writer: PropertyWriter): Set<String> {
        val name = writer.member?.name ?: return emptySet()
        return setOfNotNull(name, beanName(name))
    }

    /**
     * The bean name of the getter [name] (`getCity`, `isOpen`): its name past the prefix, the first letter lower case
     * unless the second is upper case too (`getURL`, `URL`), as Kotlin names a property and the compiler reads it.
     */
    private fun beanName(name: String): String? = BEAN_PREFIXES.firstNotNullOfOrNull { prefix ->
        name.removePrefix(prefix).takeIf { name.startsWith(prefix) && it.isNotEmpty() }?.let { base ->
            if (base.length > 1 && base[1].isUpperCase()) base else base.replaceFirstChar(Char::lowercaseChar)
        }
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

    /**
     * A property Wow's JSON writes of a class: its [writer], and the [serializer] it writes the value with when that is
     * not the one the value's class has (a property's `@JsonFormat` or `@JsonSerialize`, a module's choice).
     */
    private class Written(val writer: PropertyWriter, val serializer: ValueSerializer<*>?)

    /** The properties Wow's JSON writes of [type] as an object, its any-getter's among them. */
    private fun writersOf(type: JavaType): List<Written> {
        val writers = mutableListOf<Written>()
        StateJson.mapper.acceptJsonFormatVisitor(
            type,
            object : JsonFormatVisitorWrapper.Base() {
                override fun expectObjectFormat(type: JavaType): JsonObjectFormatVisitor? {
                    val serializer = context.findValueSerializer(type)
                    serializer.properties().forEach { writers += Written(it, ownOf(it, context)) }
                    return null
                }
            },
        )
        return writers
    }

    /**
     * The serializer [writer] writes its value with, a bean property's, when it is of another class than the one the
     * value's declared type has, as Jackson chose it for the property; null when it is that class's.
     */
    private fun ownOf(writer: PropertyWriter, context: SerializationContext): ValueSerializer<*>? {
        if (writer !is BeanPropertyWriter) return null
        val own = writer.serializer ?: context.findPrimaryPropertySerializer(writer.type, writer)
        return own.takeIf { it.javaClass != context.findValueSerializer(writer.type).javaClass }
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
