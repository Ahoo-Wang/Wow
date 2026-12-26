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

package me.ahoo.wow.manifest.tools.generate

import com.fasterxml.jackson.annotation.JsonPropertyDescription
import me.ahoo.wow.manifest.tools.codegen.StateViewDefaults
import me.ahoo.wow.manifest.tools.schema.HeldType
import me.ahoo.wow.manifest.tools.schema.JsonReading
import me.ahoo.wow.manifest.tools.schema.PropertyIndex
import me.ahoo.wow.manifest.tools.schema.PropertyKeywords
import me.ahoo.wow.manifest.tools.schema.QueryFieldKeywords
import me.ahoo.wow.manifest.tools.schema.SchemaWords
import tools.jackson.databind.node.ObjectNode
import java.math.BigDecimal
import java.math.BigInteger

/**
 * Writes what a property says of itself, beside the schema of its type: its words, its default, whether it is only
 * read or only written ([presence]), its bounds ([ValidationBounds]), how it is read ([JsonReading]), its query
 * keywords, those of the [states] among them, and the values of a map that it refers to ([references]).
 */
internal class MemberMetadata(
    states: Set<Class<*>>,
    private val presence: Presence,
    private val references: (MemberValue) -> ObjectNode?,
) {
    private val keywords = PropertyKeywords(states)

    /** The `@QueryIndex` declarations collected on [state]'s properties during this generation run. */
    fun propertyIndexes(state: Class<*>): List<PropertyIndex> = keywords.propertyIndexes(state)

    /** What the property [value] is of says of it; only what holds of each item where it is an item. */
    fun of(value: MemberValue): ObjectNode {
        val member = value.member
        val words = Json.node()
        if (!value.isItem) {
            SchemaWords.titleOf(member)?.let { words.put(SchemaWords.TITLE, it) }
            val description = SchemaWords.descriptionOf(member)
                ?: value.annotations.jackson(JsonPropertyDescription::class.java)?.value
            description?.let { words.put(SchemaWords.DESCRIPTION, it) }
        }
        StateViewDefaults.jsonPropertyDefault(member, value.type.raw)?.let { writeDefault(words, it) }
        if (presence.isReadOnly(member)) words.put(READ_ONLY, true)
        if (!value.isItem && presence.isWriteOnly(member, value.internalName)) words.put(WRITE_ONLY, true)
        references(value)?.let { words.set(SchemaMerging.ADDITIONAL_PROPERTIES, it) }
        ValidationBounds.write(words, value)
        member.field?.let { JsonReading.describe(words, member.described, it.name) }
        if (!value.isItem) keywords.write(words, member, heldBy(value.type))
        ValidationBounds.writeCounts(words, value)
        return words
    }

    private fun writeDefault(words: ObjectNode, value: Any) {
        when (value) {
            is String -> words.put(DEFAULT, value)
            is BigDecimal -> words.put(DEFAULT, value)
            is BigInteger -> words.put(DEFAULT, value)
            is Boolean -> words.put(DEFAULT, value)
            is Double -> words.put(DEFAULT, value)
            is Float -> words.put(DEFAULT, value)
            is Int -> words.put(DEFAULT, value)
            else -> words.putPOJO(DEFAULT, value)
        }
    }

    /** The class of [type]'s values, through its containers, and those of the keys of the maps that hold them. */
    private fun heldBy(type: SchemaType): HeldType {
        var current = type.value
        val keys = mutableListOf<Class<*>>()
        val seen = HashSet<SchemaType>()
        while (seen.add(current) && !isOneValue(current.raw)) {
            if (current.isMap) keys += SchemaTypes.argumentFor(current, Map::class.java, 0).value.raw
            current = containedIn(current)?.value ?: break
        }
        return HeldType(type.value.raw, current.raw, keys)
    }

    /** The type of what a value of [type] holds: a container's elements, a map's values, a referent; null for none. */
    private fun containedIn(type: SchemaType): SchemaType? {
        val container = type.raw.takeIf { it in QueryFieldKeywords.CONTAINERS }
            ?: Collection::class.java.takeIf { it.isAssignableFrom(type.raw) }
        return when {
            type.component != null -> type.component
            type.isMap -> SchemaTypes.argumentFor(type, Map::class.java, 1)
            container != null -> SchemaTypes.argumentsFor(type, container)?.singleOrNull()
            else -> References.referentOf(type)
        }
    }

    /** Whether [type], though it may be a container, is one value: a value class of the application's. */
    private fun isOneValue(type: Class<*>): Boolean =
        type.isAnnotationPresent(JvmInline::class.java) && !type.name.startsWith("kotlin.")

    private companion object {
        const val DEFAULT = "default"
        const val READ_ONLY = "readOnly"
        const val WRITE_ONLY = "writeOnly"
    }
}
