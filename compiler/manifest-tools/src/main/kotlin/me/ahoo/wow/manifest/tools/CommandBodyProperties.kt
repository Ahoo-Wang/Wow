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
import me.ahoo.wow.spi.json.WowJson
import tools.jackson.databind.BeanProperty
import tools.jackson.databind.JavaType
import tools.jackson.databind.deser.bean.BeanDeserializerBase
import tools.jackson.databind.jsonFormatVisitors.JsonFormatVisitorWrapper
import tools.jackson.databind.jsonFormatVisitors.JsonObjectFormatVisitor

/**
 * The properties of a command's body Wow reads its aggregate's id and the time it records from (#7672). The Manifest
 * names them (`idProperty`, `occurredAtProperty`, which the compiler takes from `@AggregateId` and `@OccurredAt`), and
 * Wow reads each from the body as Wow's JSON writes it, into the command its class reads.
 *
 * Whether Wow's JSON writes and reads a property is Jackson's to say: a mark on any of its accessors (the getter, the
 * field, the setter, a creator parameter of the class being read, an interface's method, one inside an annotation that
 * bundles Jackson's), the nearer mark over the one it overrides, and the class's `@JsonIgnoreProperties` with its
 * `allowGetters` and `allowSetters`. The generation, which has the classes loaded, asks Wow's JSON itself (its
 * serializer's properties and its deserializer's) and refuses a command whose class it writes or reads without one,
 * naming it.
 */
internal object CommandBodyProperties {
    /**
     * Where the commands of [fragment]'s aggregates, of the classes [types] holds by schema key, name an `@AggregateId`
     * or `@OccurredAt` property Wow's JSON does not both write and read: each by its command, its class, the mark and the
     * property.
     */
    fun problems(fragment: Manifest, types: Map<String, Class<*>>): List<String> = buildList {
        fragment.contexts.forEach { context ->
            context.aggregates.forEach { aggregate ->
                aggregate.commands.forEach { command ->
                    val type = types[Manifest.schemaKey(command.schema)] ?: return@forEach
                    val label = "${context.name}.${aggregate.name} command ${command.name} (${type.name})"
                    val named = listOfNotNull(
                        command.idProperty?.let { "@AggregateId" to it },
                        command.occurredAtProperty?.let { "@OccurredAt" to it },
                    )
                    named.forEach { (mark, property) ->
                        val missing = missing(type, property) ?: return@forEach
                        add("$label: its $mark property $property is $missing by Wow's JSON")
                    }
                }
            }
        }
    }

    /** The failure of [problems]: each command, and what to do. */
    fun problem(problems: List<String>): String =
        "Commands whose bodies Wow's JSON writes or reads without the property Wow reads their aggregate's id or " +
            "their time from: ${problems.joinToString("; ")}. Wow reads it from the body as Wow's JSON writes it, and " +
            "the command's class reads it back: remove what leaves it out (a @JsonIgnore on any of its accessors, its " +
            "setter's included, or in an annotation that bundles one, or its name in @JsonIgnoreProperties), or mark a " +
            "property Wow's JSON writes and reads."

    /** How Wow's JSON leaves [property] of [type] out; null when it writes and reads it. */
    private fun missing(type: Class<*>, property: String): String? {
        val written = property in written(type)
        val read = property in read(type)
        return when {
            written && read -> null
            !written && !read -> "neither written nor read"
            !written -> "not written"
            else -> "not read"
        }
    }

    /** The names of the properties Wow's JSON writes of [type], as its serializer has them. */
    private fun written(type: Class<*>): Set<String> {
        val names = HashSet<String>()
        WowJson.mapper.acceptJsonFormatVisitor(
            WowJson.mapper.constructType(type),
            object : JsonFormatVisitorWrapper.Base() {
                override fun expectObjectFormat(type: JavaType): JsonObjectFormatVisitor =
                    object : JsonObjectFormatVisitor.Base(context) {
                        override fun property(prop: BeanProperty) {
                            names += prop.name
                        }

                        override fun optionalProperty(prop: BeanProperty) {
                            names += prop.name
                        }
                    }
            },
        )
        return names
    }

    /**
     * The names of the properties Wow's JSON reads into [type], as its deserializer has them: a bean's properties and
     * its creator's parameters but those it ignores (a creator parameter whose property is ignored is passed no value,
     * as a record's component whose accessor an interface marks); another deserializer's known names.
     */
    private fun read(type: Class<*>): Set<String> {
        val mapper = WowJson.mapper
        val deserializer = mapper._deserializationContext().findRootValueDeserializer(mapper.constructType(type))
        val bean = deserializer as? BeanDeserializerBase
            ?: return deserializer.knownPropertyNames.orEmpty().mapTo(HashSet()) { it.toString() }
        return (bean.properties().asSequence() + bean.creatorProperties().asSequence())
            .filterNot { it.isIgnorable }.mapTo(HashSet()) { it.name }
    }
}
