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

import me.ahoo.wow.manifest.tools.generate.DeclaredSchemas
import me.ahoo.wow.manifest.tools.generate.References
import me.ahoo.wow.manifest.tools.generate.SchemaGuards
import me.ahoo.wow.manifest.tools.generate.SchemaType
import me.ahoo.wow.manifest.tools.generate.SchemaTypes
import me.ahoo.wow.manifest.tools.model.DeclaredProperties
import tools.jackson.databind.BeanDescription
import java.lang.reflect.Member

/**
 * The values of the any-getters Wow's JSON writes of the classes the generator describes, and the build's check that
 * none can hold a sensitive value (#7771). Wow's JSON writes an any-getter's entries beside the class's properties,
 * under keys the schema does not declare: the class is open ([OpenClasses]), and a read takes what is under such a key
 * as a value of unknown kind, which no mask reaches. So a sensitive value among them would be answered and published
 * as stored, by every read and the published stream.
 *
 * An any-getter is read for each use of its class, its map's type resolved with the type arguments of that use (a
 * `Box<T>` whose map holds `T`, used as `Box<Iban>`), a use whose arguments differ only in taking null read once, and
 * only where Wow's writer writes its entries ([DeclaredProperties.anyGetterPlace]): not a map class's, nor one of a
 * class written by a serializer of its own. It is named as the writer names it: its property, or its method's name.
 */
internal class AnyGetterValues(private val declared: DeclaredSchemas) {
    /** An any-getter by the [name] Wow's writer gives it, of the use [owner] of its class, its map's type [map]. */
    private class Held(
        val owner: SchemaType,
        val name: String,
        val map: SchemaType,
        val annotations: List<Annotation>,
    ) {
        /** The use as an author writes it: its class and its type arguments, `Box<Iban>`. */
        val label: String = nameOf(owner)
    }

    /** What reading one any-getter found: a sensitive value, or why its values cannot be read. */
    private sealed interface Found {
        data class Sensitive(val what: String) : Found

        data class Unread(val why: String) : Found

        data class Reference(val type: String) : Found
    }

    private data class UnwrappedValues(val type: Class<*>, val keys: List<Class<*>>, val resolved: SchemaType)

    private val held = LinkedHashMap<SchemaType, Held>()

    /**
     * Notes the any-getter of [type], the use of a class [description] describes, when it has one and Wow's writer
     * writes its entries, under the name [written] gives (null when it writes none).
     */
    fun note(type: SchemaType, description: BeanDescription, written: () -> String?) {
        val anyGetter = description.findAnyGetter() ?: return
        val name = written() ?: return
        val owner = type.plain
        held.getOrPut(owner) {
            val member = anyGetter.annotated as Member
            Held(
                owner,
                name,
                SchemaTypes.memberType(owner, member, preferLowerBound = true),
                anyGetter.annotated.annotations.asList(),
            )
        }
    }

    /**
     * Fails where a noted any-getter's map can hold a sensitive value, naming each class, its any-getter and the
     * sensitive value type or property, or where the generator cannot describe its values, naming each class and its
     * any-getter, then the generator's reason and way out. [generate] gives the schemas the generator writes of a type
     * and of the types it refers to, the type's own under the key given with it or, where it is a definition, under its
     * definition's key; it may note more any-getters, which are read in turn.
     */
    fun requireUnsensitive(generate: (key: String, type: SchemaType) -> Map<String, Any?>) {
        val sensitive = mutableListOf<String>()
        val unread = mutableListOf<String>()
        val references = mutableListOf<String>()
        val read = HashSet<SchemaType>()
        while (true) {
            val next = held.values.firstOrNull { it.owner !in read } ?: break
            read += next.owner
            when (val found = foundIn(next, generate)) {
                is Found.Sensitive -> sensitive += "${next.label}'s any-getter ${next.name} holds ${found.what}"
                is Found.Unread -> unread += "${next.label}'s any-getter ${next.name}: ${found.why}"
                is Found.Reference -> references += "${next.label}'s any-getter ${next.name} holds ${found.type}"
                null -> Unit
            }
        }
        check(sensitive.isEmpty() && unread.isEmpty() && references.isEmpty()) {
            listOfNotNull(
                references.takeIf { it.isNotEmpty() }?.let {
                    "References among the entries of an any-getter, which the build does not read: " +
                        "${it.joinToString("; ")}. $REFERENCE_REMEDY"
                },
                sensitive.takeIf { it.isNotEmpty() }?.let {
                    "Sensitive values among the entries of an any-getter: ${it.joinToString("; ")}. $REMEDY"
                },
                unread.takeIf { it.isNotEmpty() }?.let {
                    "Values of an any-getter the build cannot read for sensitive values: ${it.joinToString(" ")}"
                },
            ).joinToString(" ")
        }
    }

    /** What [held]'s map can hold: a sensitive value type or the first sensitive property, its values unread, or null. */
    private fun foundIn(held: Held, generate: (String, SchemaType) -> Map<String, Any?>): Found? {
        References.firstAmongValues(held.map)?.let { return Found.Reference(nameOf(it)) }
        val values = valuesOf(held.map)
        (values.keys + values.type).firstOrNull { it.sensitiveValueType() != null }
            ?.let { return Found.Sensitive("the @Sensitive value type ${it.name}") }
        MapKeys.stopOf(values.keys, held.annotations) { it.sensitiveValueType() != null }
            ?.let { return Found.Unread("its entries are keyed by $it") }
        QueryFieldKeywords.heldBy(values.type, values.resolved.arguments.map { valuesOf(it).type })
            ?.let { (wrapper, type) ->
                return Found.Sensitive(
                    "the @Sensitive value type ${type.name} through the type parameter of the generic value class " +
                        "${wrapper.name}, which the schema describes as any value",
                )
            }
        SchemaGuards.unwrittenIn(held.map, declared)?.let { return Found.Unread(it) }
        val key = values.resolved.raw.name
        val schemas = try {
            generate(key, held.map)
        } catch (stopped: IllegalStateException) {
            return unread(stopped)
        }
        return UnmaskableSensitives.sensitiveIn(schemas, key, preservePath = true)
            ?.let { Found.Sensitive("the @Sensitive value $it") }
    }

    /** Unwraps [type] through containers, collecting map key classes along the way. */
    private fun valuesOf(type: SchemaType): UnwrappedValues {
        var current = type.value
        val keys = mutableListOf<Class<*>>()
        val seen = HashSet<SchemaType>()
        while (seen.add(current) && !isValueType(current.raw)) {
            val container = current.raw.takeIf { it in QueryFieldKeywords.CONTAINERS }
                ?: Collection::class.java.takeIf { Collection::class.java.isAssignableFrom(current.raw) }
            if (current.isMap) {
                keys += SchemaTypes.argumentFor(current, Map::class.java, 0).value.raw
            }
            val contained = when {
                current.component != null -> current.component
                current.isMap -> SchemaTypes.argumentFor(current, Map::class.java, 1)
                container != null -> SchemaTypes.argumentsFor(current, container)?.singleOrNull()
                else -> References.referentOf(current)
            } ?: break
            current = contained.value
        }
        return UnwrappedValues(current.raw, keys, current)
    }

    private fun isValueType(type: Class<*>): Boolean =
        type.isAnnotationPresent(JvmInline::class.java) && !type.name.startsWith("kotlin.")

    /**
     * The generator's stop [stopped] on the values (a `check` or an `error` of its own), its reason and way out, as what
     * reading them found; rethrown when it is thrown elsewhere.
     */
    private fun unread(stopped: IllegalStateException): Found {
        val origin = stopped.stackTrace.firstOrNull()?.className.orEmpty()
        if (!origin.startsWith(GENERATOR_PACKAGE)) throw stopped
        return Found.Unread(stopped.message.orEmpty())
    }

    companion object {
        /** What an author does of a sensitive value among an any-getter's entries. */
        const val REMEDY: String =
            "Wow's JSON writes an any-getter's entries beside the class's properties, under keys its schema does not " +
                "declare, so every read would answer and publish such a value as stored: hold it in a property of its " +
                "own, which a read masks."

        /** What an author does of a reference among an any-getter's entries. */
        const val REFERENCE_REMEDY: String =
            "Wow's JSON writes a reference as what it refers to, an empty one as null, and the build describes a " +
                "reference only as a property's or a container's: hold what it refers to, X?, in the map instead."

        /** Where the generator's own checks are: a stop thrown there is the generator's, with its way out. */
        private const val GENERATOR_PACKAGE = "me.ahoo.wow."

        /** [type] as an author writes it: its class, and its type arguments, each so. */
        private fun nameOf(type: SchemaType): String = type.value.let { bare ->
            bare.raw.name +
                bare.arguments.takeIf { it.isNotEmpty() }?.joinToString(", ", "<", ">") { nameOf(it) }.orEmpty()
        }
    }
}
