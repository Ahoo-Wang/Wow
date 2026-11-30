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

package me.ahoo.wow.spi.json

import com.fasterxml.jackson.annotation.JsonProperty
import com.fasterxml.jackson.annotation.JsonTypeInfo
import me.ahoo.wow.api.annotation.InternalWowApi
import tools.jackson.databind.BeanDescription
import tools.jackson.databind.JsonNode
import tools.jackson.databind.SerializationConfig
import tools.jackson.databind.cfg.MapperConfig
import tools.jackson.databind.introspect.Annotated
import tools.jackson.databind.introspect.BeanPropertyDefinition
import tools.jackson.databind.introspect.NopAnnotationIntrospector
import tools.jackson.databind.json.JsonMapper
import tools.jackson.databind.module.SimpleModule
import tools.jackson.databind.ser.BeanPropertyWriter
import tools.jackson.databind.ser.ValueSerializerModifier

/**
 * How a command's body built in process is written as JSON: with exactly what its class reads (#7534, #7574), so that
 * the body a forward, a command topic or a stored schedule carries reads back as the object it was written from, and
 * holds no value its class does not read, which a node of a release that lacks it would refuse as a property its
 * command does not have. Every Wow writer of a command's body from its object writes through [mapper]: the cluster
 * codec's wire, a schedule's stored command, the ledger's records and the Kotlin client's bodies.
 *
 * - Every property the class reads is written, a write-only one (`@JsonProperty(access = WRITE_ONLY)`) included, which
 *   Wow's JSON leaves out of everything else it writes.
 * - No property the class does not read is written: a getter with no field, setter or constructor parameter behind it
 *   (a computed property, annotated or not, a lazy one), a read-only one, one its `@JsonIgnoreProperties` lets be
 *   written and not read, an attribute a writer appends. A computed property that is a polymorphic value's type id
 *   (`@JsonTypeInfo(include = EXISTING_PROPERTY)`) is read, as the type, and written.
 * - A `null` is written as `null` and a default as its value: no value is left out for looking unset, since a nullable
 *   property whose default is not `null` reads a missing value as that default.
 * - A value written by a serializer of its own (`@JsonSerialize(using = …)`, `@JsonValue`) is written as it writes it.
 *
 * A property the class reads and has no getter for (a Java setter with no getter, a Kotlin `private val` constructor
 * parameter), or one it ignores, cannot be carried: set in code, its value stays where the command was built.
 */
@InternalWowApi
object CommandBodyJson {
    /** The mapper that writes a command's body: Wow's configuration, writing what the body's class reads. */
    val mapper: JsonMapper = WowJson.builder().addModule(WrittenAsRead).build()

    /** [body] as the JSON tree [mapper] writes. */
    fun tree(body: Any): JsonNode = mapper.valueToTree(body)

    /** [body] as the JSON text [mapper] writes. */
    fun text(body: Any): String = mapper.writeValueAsString(body)

    /** [body] as the JSON bytes [mapper] writes. */
    fun bytes(body: Any): ByteArray = mapper.writeValueAsBytes(body)

    /** Writes what a class reads: its access marks read from the reader's side, and its other properties left out. */
    private object WrittenAsRead : SimpleModule("wow-command-body") {
        override fun setupModule(context: SetupContext) {
            super.setupModule(context)
            context.insertAnnotationIntrospector(ReadersAccess)
            context.addSerializerModifier(ReadProperties)
        }
    }

    /**
     * A property's access as its reader has it: a write-only property, which the class reads, is written, and a
     * read-only one, which it does not read, is not.
     */
    private object ReadersAccess : NopAnnotationIntrospector() {
        override fun findPropertyAccess(config: MapperConfig<*>, ann: Annotated): JsonProperty.Access? =
            when (ann.getAnnotation(JsonProperty::class.java)?.access) {
                JsonProperty.Access.WRITE_ONLY -> JsonProperty.Access.READ_WRITE
                JsonProperty.Access.READ_ONLY -> JsonProperty.Access.WRITE_ONLY
                else -> null
            }
    }

    /** Leaves out a property the class does not read. */
    private object ReadProperties : ValueSerializerModifier() {
        override fun changeProperties(
            config: SerializationConfig,
            beanDesc: BeanDescription.Supplier,
            beanProperties: List<BeanPropertyWriter>,
        ): List<BeanPropertyWriter> {
            val description = beanDesc.get()
            val read = description.findProperties().filter { it.isRead() }.mapTo(HashSet()) { it.name }
            val ignored = config.getDefaultPropertyIgnorals(description.beanClass, description.classInfo)
                ?.findIgnoredForDeserialization().orEmpty()
            val typeIds = typeIdsOf(description.beanClass)
            return beanProperties.filterTo(ArrayList()) { writer ->
                writer.name in typeIds || (writer.name in read && writer.name !in ignored)
            }
        }

        /** Whether the class reads the property: into a field, through a setter or as a constructor's parameter. */
        private fun BeanPropertyDefinition.isRead(): Boolean = hasField() || hasSetter() || hasConstructorParameter()

        /** The properties that hold [type]'s type id, which a reader of a type it extends reads as its subtype. */
        private fun typeIdsOf(type: Class<*>): Set<String> = supertypesOf(type)
            .mapNotNull { it.getAnnotation(JsonTypeInfo::class.java) }
            .filter { it.include == JsonTypeInfo.As.EXISTING_PROPERTY }
            .mapTo(HashSet()) { it.property.ifEmpty { it.use.defaultPropertyName } }

        private fun supertypesOf(type: Class<*>): Sequence<Class<*>> = sequence {
            val seen = HashSet<Class<*>>()
            val pending = ArrayDeque(listOf(type))
            while (pending.isNotEmpty()) {
                val next = pending.removeFirst()
                if (seen.add(next)) {
                    yield(next)
                    next.superclass?.let(pending::addLast)
                    pending.addAll(next.interfaces)
                }
            }
        }
    }
}
