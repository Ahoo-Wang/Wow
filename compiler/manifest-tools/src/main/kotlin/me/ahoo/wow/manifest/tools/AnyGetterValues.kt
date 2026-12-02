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
 * `Box<T>` whose map holds `T`, used as `Box<Iban>`), and only where Wow's writer writes its entries
 * ([WrittenProperties.anyGetterPlace]): not a map class's, nor one of a class written by a serializer of its own. It is
 * named as the writer names it: its property, or its method's name.
 *
 * The map's values are read as the generator reads a property's ([QueryFieldKeywords]): the sensitive value type they
 * are, or a map among them is keyed by, or a generic value class among them holds through its type parameter; and
 * below them, the `x-wow-sensitive` of the schema the generator itself writes of their class, walked as
 * [UnmaskableSensitives] walks a payload's, through references, items, map values, listed subtypes and a recursive
 * type's own. An open class among them is read for its own any-getter in turn. The keys of the any-getter's own map
 * are written as property names, so a sensitive value type keying it is one too. A write-only sensitive property among
 * the values is refused as well, though Wow's JSON does not write it: an entry is answered whole, so a value stored
 * before the mark would be answered as stored.
 *
 * What is read is the values' declared type. A value declared as `Any?` (or `Object`) or as a JSON tree is of unknown
 * kind and is not looked into, as a property of that type is not; a value declared as an interface, an abstract or
 * open class with no listed subtypes, or a sealed type with no type id is read as declared, so a sensitive value a
 * subtype holds at run time is not seen. A value class among them is read whole, as one value. A class the generator
 * cannot describe without a declared schema (one written by a serializer of its own or as a `@JsonValue`) fails the
 * check, naming the class and its any-getter, with the generator's reason and its way out.
 */
internal class AnyGetterValues(private val keywords: QueryFieldKeywords) {
    /** An any-getter by the [name] Wow's writer gives it, of the use [owner] of its class, its map's type [map]. */
    private class Held(val owner: ResolvedType, val name: String, val map: ResolvedType)

    private val held = LinkedHashMap<ResolvedType, Held>()

    /**
     * Notes the any-getter of [type], the use of a class [description] describes, when it has one and Wow's writer
     * writes its entries, under the name [written] gives (null when it writes none).
     */
    fun note(type: ResolvedType, description: BeanDescription, written: () -> String?) {
        val anyGetter = description.findAnyGetter() ?: return
        val name = written() ?: return
        held[type] = Held(type, name, resolved(type, anyGetter.annotated))
    }

    /**
     * Fails, naming each class, its any-getter and the sensitive value type or property, where a noted any-getter's map
     * can hold a sensitive value. [generate] gives the schemas the generator writes of a type and of the types it
     * refers to, the type's own under the key given with it or, where it is a definition, under its definition's key;
     * it may note more any-getters, which are read in turn.
     */
    fun requireUnsensitive(generate: (key: String, type: ResolvedType) -> Map<String, Any?>) {
        val problems = mutableListOf<String>()
        val read = HashSet<ResolvedType>()
        while (true) {
            val next = held.values.firstOrNull { it.owner !in read } ?: break
            read += next.owner
            sensitiveIn(next, generate)?.let { problems += "${next.owner}'s any-getter ${next.name} holds $it" }
        }
        check(problems.isEmpty()) {
            "Sensitive values among the entries of an any-getter: ${problems.joinToString("; ")}. $REMEDY"
        }
    }

    /** The sensitive value type, or the first sensitive property, [held]'s map can hold; null when it holds none. */
    private fun sensitiveIn(held: Held, generate: (String, ResolvedType) -> Map<String, Any?>): String? {
        keywords.sensitiveTypeIn(held.map)?.let { return "the @Sensitive value type ${it.name}" }
        keywords.heldGenericallyIn(held.map)?.let { (wrapper, type) ->
            return "the @Sensitive value type ${type.name} through the type parameter of the generic value class " +
                "${wrapper.name}, which the schema describes as any value"
        }
        val values = keywords.valueTypeOf(held.map)
        val type = values.erasedType
        if (type == Any::class.java || PLATFORM_PACKAGES.any { type.name.startsWith(it) } || type.kotlin.isValue) {
            return null
        }
        // Keyed by the class of its values, the place a property below them is named by when the schema is inlined.
        val schemas = try {
            generate(type.name, values)
        } catch (stopped: IllegalStateException) {
            return stop(stopped)
        } catch (stopped: IllegalArgumentException) {
            return stop(stopped)
        }
        return UnmaskableSensitives.sensitiveIn(schemas, type.name)?.let { "the @Sensitive value $it" }
    }

    /** What the generator said when it stopped on the values' class: its reason, and its way out. */
    private fun stop(stopped: RuntimeException): String =
        "values the build cannot read for sensitive ones: ${stopped.message.orEmpty().removeSuffix(".")}"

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
        is ParameterizedType -> TYPES.resolve(
            type.rawType,
            *type.actualTypeArguments.map { resolved(it, bindings) }.toTypedArray(),
        )
        is WildcardType -> resolved(type.lowerBounds.firstOrNull() ?: type.upperBounds.first(), bindings)
        is TypeVariable<*> -> bindings.findBoundType(type.name) ?: TYPES.resolve(bindings, type)
        else -> TYPES.resolve(bindings, type)
    }

    companion object {
        /** What an author does of a sensitive value among an any-getter's entries. */
        const val REMEDY: String =
            "Wow's JSON writes an any-getter's entries beside the class's properties, under keys its schema does not " +
                "declare, so every read would answer and publish such a value as stored: hold it in a property of its " +
                "own, which a read masks."

        private val PLATFORM_PACKAGES = listOf("java.", "javax.", "kotlin.")
        private val TYPES = TypeResolver()
    }
}
