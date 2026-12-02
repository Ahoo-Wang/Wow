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

import com.fasterxml.classmate.ResolvedType
import com.fasterxml.classmate.TypeBindings
import com.fasterxml.classmate.TypeResolver
import tools.jackson.databind.BeanDescription
import java.lang.reflect.AnnotatedElement
import java.lang.reflect.Field
import java.lang.reflect.Method
import java.lang.reflect.ParameterizedType
import java.lang.reflect.Type
import java.lang.reflect.TypeVariable
import java.lang.reflect.WildcardType

/**
 * The values of the any-getters Wow's JSON writes of the classes the generator describes, and the build's check that
 * none can hold a sensitive value (#7771). Wow's JSON writes an any-getter's entries beside the class's properties,
 * under keys the schema does not declare: the class is open ([OpenClasses]), and a read takes what is under such a key
 * as a value of unknown kind, which no mask reaches. So a sensitive value among them would be answered and published
 * as stored, by every read and the published stream.
 *
 * An any-getter is read for each use of its class, its map's type resolved with the type arguments of that use (a
 * `Box<T>` whose map holds `T`, used as `Box<Iban>`), a use whose arguments differ only in taking null read once, and
 * only where Wow's writer writes its entries ([WrittenProperties.anyGetterPlace]): not a map class's, nor one of a class
 * written by a serializer of its own. It is named as the writer names it: its property, or its method's name.
 *
 * The map is read exactly as a property of its type is. Its values' sensitive value type, a map among them keyed by one,
 * and a generic value class among them holding one are read as [QueryFieldKeywords] reads a property's. Then the
 * generator writes the schema of the map's whole declared type, nothing skipped, and its `x-wow-sensitive` is walked as
 * [UnmaskableSensitives] walks a payload's, through references, items, map values, listed subtypes and a recursive
 * type's own. An open class met there is read for its own any-getter in turn. The keys of the any-getter's own map are
 * written as property names, so a sensitive value type keying it is refused too. A write-only sensitive property among
 * the values is refused as well, though Wow's JSON does not write it: an entry is answered whole, with nothing removed
 * by name, so a value stored before the mark would be answered as stored.
 *
 * What is read is the values' declared type, so the check is as good as the generator's description of it (a reference
 * is described as its referent, [ReferenceTypes]). A value declared exactly `Any?` (or `Object`) or as a JSON tree is not
 * looked into, as a property of that type is not; one declared as an interface, an abstract or open class with no
 * listed subtypes, or a sealed type with no type id is read as declared, so a sensitive value a subtype holds at run
 * time is not seen. Where the generator stops on the values, as it does on a property of their type (a value class,
 * a class written by a serializer of its own or as a `@JsonValue`, or a platform class Wow's JSON writes as no object
 * and no scalar, such as a `Map.Entry` or an `AtomicReference`, with no declared schema), the check refuses the class,
 * naming it and its any-getter, then the generator's own reason and way out.
 */
internal class AnyGetterValues(
    private val keywords: QueryFieldKeywords,
    private val overrides: SchemaOverrides,
) {
    /** An any-getter by the [name] Wow's writer gives it, of the use [owner] of its class, its map's type [map]. */
    private class Held(val owner: ResolvedType, val name: String, val map: ResolvedType) {
        /** The use as an author writes it: its class and its type arguments, `Box<Iban>`. */
        val label: String = nameOf(owner)
    }

    /** What reading one any-getter found: a sensitive value, or why its values cannot be read. */
    private sealed interface Found {
        data class Sensitive(val what: String) : Found

        data class Unread(val why: String) : Found
    }

    private val held = LinkedHashMap<ResolvedType, Held>()

    /** Resolves the any-getters' types, its cache of the project's classes going with this generation. */
    private val types = TypeResolver()

    /**
     * Notes the any-getter of [type], the use of a class [description] describes, when it has one and Wow's writer
     * writes its entries, under the name [written] gives (null when it writes none).
     */
    fun note(type: ResolvedType, description: BeanDescription, written: () -> String?) {
        val anyGetter = description.findAnyGetter() ?: return
        val name = written() ?: return
        val owner = plain(type)
        held.getOrPut(owner) { Held(owner, name, resolved(owner, anyGetter.annotated)) }
    }

    /**
     * Fails where a noted any-getter's map can hold a sensitive value, naming each class, its any-getter and the
     * sensitive value type or property, or where the generator cannot describe its values, naming each class and its
     * any-getter, then the generator's reason and way out. [generate] gives the schemas the generator writes of a type
     * and of the types it refers to, the type's own under the key given with it or, where it is a definition, under its
     * definition's key; it may note more any-getters, which are read in turn.
     */
    fun requireUnsensitive(generate: (key: String, type: ResolvedType) -> Map<String, Any?>) {
        val sensitive = mutableListOf<String>()
        val unread = mutableListOf<String>()
        val read = HashSet<ResolvedType>()
        while (true) {
            val next = held.values.firstOrNull { it.owner !in read } ?: break
            read += next.owner
            when (val found = foundIn(next, generate)) {
                is Found.Sensitive -> sensitive += "${next.label}'s any-getter ${next.name} holds ${found.what}"
                is Found.Unread -> unread += "${next.label}'s any-getter ${next.name}: ${found.why}"
                null -> Unit
            }
        }
        check(sensitive.isEmpty() && unread.isEmpty()) {
            listOfNotNull(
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
    private fun foundIn(held: Held, generate: (String, ResolvedType) -> Map<String, Any?>): Found? {
        keywords.sensitiveTypeIn(held.map)?.let { return Found.Sensitive("the @Sensitive value type ${it.name}") }
        keywords.heldGenericallyIn(held.map)?.let { (wrapper, type) ->
            return Found.Sensitive(
                "the @Sensitive value type ${type.name} through the type parameter of the generic value class " +
                    "${wrapper.name}, which the schema describes as any value",
            )
        }
        // A property of the map's type stops on a platform class among its values the generator would misdescribe.
        overrides.unwrittenIn(held.map)?.let { return Found.Unread(it) }
        // Keyed by the class of its values, the place a property below them is named by when the schema is inlined.
        val key = keywords.valueTypeOf(held.map).erasedType.name
        val schemas = try {
            generate(key, held.map)
        } catch (stopped: IllegalStateException) {
            return unread(stopped)
        }
        return UnmaskableSensitives.sensitiveIn(schemas, key)?.let { Found.Sensitive("the @Sensitive value $it") }
    }

    /**
     * The generator's stop [stopped] on the values (a `check` or an `error` of its own), its reason and way out, as what
     * reading them found; rethrown when it is thrown elsewhere, a failure of the libraries the generator uses, which is
     * not the author's.
     */
    private fun unread(stopped: IllegalStateException): Found {
        val origin = stopped.stackTrace.firstOrNull()?.className.orEmpty()
        if (!origin.startsWith(GENERATOR_PACKAGE)) throw stopped
        return Found.Unread(stopped.message.orEmpty())
    }

    /** [type] with each type argument that takes null as its value type: a use read once whatever takes null. */
    private fun plain(type: ResolvedType): ResolvedType {
        val bare = TypeArguments.nullableValue(type) ?: type
        val arguments = bare.typeParameters
        return if (arguments.isEmpty()) bare else types.resolve(bare.erasedType, *arguments.map(::plain).toTypedArray())
    }

    /** The type of the any-getter [member] declares, resolved with the type arguments of [owner], its class's use. */
    private fun resolved(owner: ResolvedType, member: AnnotatedElement): ResolvedType {
        val field = member as? Field
        val declaring = field?.declaringClass ?: (member as Method).declaringClass
        val declared = field?.genericType ?: (member as Method).genericReturnType
        return resolved(declared, owner.findSupertype(declaring)?.typeBindings ?: TypeBindings.emptyBindings())
    }

    /**
     * [type] with [bindings]: a type variable bound where the class is used, and a wildcard's bound kept, its lower
     * bound, the values' own type, where it has one (classmate takes its upper bound). A generic array classmate
     * resolves itself, its component with [bindings].
     */
    private fun resolved(type: Type, bindings: TypeBindings): ResolvedType = when (type) {
        is ParameterizedType -> types.resolve(
            type.rawType,
            *type.actualTypeArguments.map { resolved(it, bindings) }.toTypedArray(),
        )
        is WildcardType -> resolved(type.lowerBounds.firstOrNull() ?: type.upperBounds.first(), bindings)
        is TypeVariable<*> -> bindings.findBoundType(type.name) ?: types.resolve(bindings, type)
        else -> types.resolve(bindings, type)
    }

    companion object {
        /** What an author does of a sensitive value among an any-getter's entries. */
        const val REMEDY: String =
            "Wow's JSON writes an any-getter's entries beside the class's properties, under keys its schema does not " +
                "declare, so every read would answer and publish such a value as stored: hold it in a property of its " +
                "own, which a read masks."

        /** Where the generator's own checks are: a stop thrown there is the generator's, with its way out. */
        private const val GENERATOR_PACKAGE = "me.ahoo.wow."

        /** [type] as an author writes it: its class, and its type arguments, each so. */
        private fun nameOf(type: ResolvedType): String = type.erasedType.name +
            type.typeParameters.takeIf { it.isNotEmpty() }?.joinToString(", ", "<", ">") { nameOf(it) }.orEmpty()
    }
}
