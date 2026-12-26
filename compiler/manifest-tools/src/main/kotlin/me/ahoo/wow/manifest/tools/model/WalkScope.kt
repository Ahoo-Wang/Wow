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

package me.ahoo.wow.manifest.tools.model

import com.fasterxml.jackson.annotation.JsonInclude
import tools.jackson.databind.BeanProperty
import tools.jackson.databind.JavaType
import tools.jackson.databind.introspect.BeanPropertyDefinition
import tools.jackson.databind.json.JsonMapper
import tools.jackson.databind.jsontype.TypeSerializer
import tools.jackson.databind.util.NameTransformer
import me.ahoo.wow.manifest.tools.model.WrittenNode as Node

/**
 * What the parts of one walk ([WrittenModelWalk]) share: the two mappers' contexts, entered through their underscored
 * accessors, which are public, what the walk asks through them, and the unwrapped value it is in.
 */
internal class WalkScope(val writer: JsonMapper, reader: JsonMapper) {
    val writing = writer._serializationContext()
    val reading = reader._deserializationContext()
    val config = writing.config
    val introspector = config.annotationIntrospector
    val lookups = WrittenLookups(writer, reader, writing, reading)
    val hierarchies = WrittenHierarchies(writing, reading)
    val growing = GrowingTypes(writing, reading, hierarchies, writer, lookups)
    val heldValues = HeldValues(writing, lookups)
    val laterValues = LaterValues()

    /** The names an unwrapped value's properties take in the owner's place, while the walk is in one. */
    var unwrapping: NameTransformer = NameTransformer.NOP
        private set

    /** The classes of the unwrapped values the walk is in, outermost first: none outside an unwrapped value. */
    var unwrappedClasses: List<Class<*>> = emptyList()
        private set

    /** [block]'s node with [names] active for unwrapped properties of [type]. */
    fun unwrappedIn(names: NameTransformer?, type: Class<*>, block: () -> Node): Node {
        val outer = unwrapping
        val outerClasses = unwrappedClasses
        unwrapping = names ?: NameTransformer.NOP
        unwrappedClasses = if (names == null) emptyList() else outerClasses + type
        try {
            return block()
        } finally {
            unwrapping = outer
            unwrappedClasses = outerClasses
        }
    }

    /** The type id's serializer of a value of [type] that [property] holds: the property's own, else its type's. */
    fun typeSerializerOf(type: JavaType, property: BeanProperty?): TypeSerializer? = attempt {
        property?.member?.let { writing.findPropertyTypeSerializer(type, it) } ?: writing.findTypeSerializer(type)
    }
}

/**
 * The object whose properties the walk is at: its [type], the properties Jackson's descriptions say the writer [writes]
 * and the reader [reads] of it, whether a [builder] reads it and whether no reader of its properties does
 * ([unreadable]), and what its [kotlin] type says of its properties' ([KotlinHolder]).
 */
internal class WalkedOwner(
    val type: JavaType,
    val writes: List<BeanPropertyDefinition>,
    val reads: List<BeanPropertyDefinition>,
    val builder: Boolean,
    val unreadable: Boolean,
    val kotlin: KotlinHolder,
    sentInclusions: () -> Map<String, JsonInclude.Value>,
) {
    /** The inclusion of each property a command's body holds, by its name, found when a property only read asks. */
    val sent: Map<String, JsonInclude.Value> by lazy(sentInclusions)
}
