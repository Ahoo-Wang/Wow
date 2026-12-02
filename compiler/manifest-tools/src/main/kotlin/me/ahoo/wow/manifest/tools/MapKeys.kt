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

import com.fasterxml.jackson.annotation.JsonKey
import me.ahoo.wow.spi.json.StateJson
import tools.jackson.databind.ValueSerializer
import tools.jackson.databind.annotation.JsonSerialize

/**
 * The classes a map may be keyed by (#7833). Wow's JSON writes a key as text: a scalar Wow describes
 * ([WireTypes.SCALARS]) as its value, an enumeration by its constant's name or its `@JsonValue`, a value type by its
 * member's value ([ValueMember]: a Kotlin value class's property, a `@JsonValue` member), and a class whose author says
 * how (a `@JsonKey` member, or a key serializer of its class, `@JsonSerialize(keyUsing = …)`) as that says. Any other
 * class, a data class, an interface, `Any` or a value type over one, has no key serializer, and Jackson writes it by its
 * `toString`: a key that may hold any of its values (`ExtraCard(holder=h, number=N-1)`), which no schema describes,
 * since a JSON object's keys are free text, and no mask reaches, since a key is a name. So a map keyed by one stops the
 * generation, a property's at any depth of its containers ([QueryKeywords]) and an any-getter's ([AnyGetterValues]).
 * A key serializer the property gives its map (`@JsonSerialize(keyUsing = …)` on the property) is the author's word on
 * how its keys are written, as it is for the property's own schema ([SchemaOverrides]): no stop. A schema the module
 * declares for the property or the key's class does not lift it: Jackson writes the key by its `toString` whatever a
 * schema says.
 */
internal object MapKeys {
    /** Whether Wow's JSON writes a key of [type] as text that names a value of it, not by its `toString`. */
    fun isText(type: Class<*>): Boolean = when {
        type in WireTypes.SCALARS || isKeyedByAuthor(type) -> true
        // A reference, which [ReferenceTypes] stops on as a key, with its own way out.
        StateJson.mapper.typeFactory.constructType(type).isReferenceType -> true
        else -> ValueMember.of(type)?.let { isText(it.rawType) } ?: type.isEnum
    }

    /** Whether [type] says how it is written as a key: a `@JsonKey` member, or its class's key serializer. */
    private fun isKeyedByAuthor(type: Class<*>): Boolean {
        val classes = generateSequence(type) { it.superclass } + type.interfaces.asSequence()
        return classes.any { owner ->
            val serializer = owner.getAnnotation(JsonSerialize::class.java)?.keyUsing?.java
            (serializer != null && serializer != ValueSerializer.None::class.java) ||
                (owner.declaredMethods.asSequence() + owner.declaredFields.asSequence())
                    .any { it.getAnnotation(JsonKey::class.java)?.value == true }
        }
    }

    /**
     * Why the property [field], of [annotations], stops for a key among [keys], the classes of the keys of its maps at
     * any depth: the first Wow's JSON writes by its `toString` ([isText]); null when none does, or when the property
     * gives its keys a serializer of its own.
     */
    fun stopOf(field: String, keys: List<Class<*>>, annotations: List<Annotation>): String? {
        val keyUsing = annotations.filterIsInstance<JsonSerialize>()
            .any { it.keyUsing.java != ValueSerializer.None::class.java }
        if (keyUsing) return null
        return keys.firstOrNull { !isText(it) }?.let { "$field keys a map by ${it.name}, ${why(it)}" }
    }

    /** Why a map keyed by [key], a class Wow's JSON writes by its `toString`, stops the generation, and the ways out. */
    fun why(key: Class<*>): String =
        "which Wow's JSON writes as a key by its toString, having no key serializer of ${key.simpleName}, so a key " +
            "may hold any of its values, which no schema describes and no mask reaches: key the map by a String, a " +
            "number, an enumeration or a value type written as one, give ${key.simpleName} a @JsonKey member or the " +
            "property a key serializer (@JsonSerialize(keyUsing = …)), or hold the entries as a list of objects, the " +
            "key a property."
}
