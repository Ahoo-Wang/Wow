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
import tools.jackson.databind.jsonFormatVisitors.JsonFormatVisitorWrapper
import tools.jackson.databind.jsonFormatVisitors.JsonObjectFormatVisitor

/**
 * The properties of a command's body Wow reads its aggregate's id and the time it records from (#7672). The Manifest
 * names them (`idProperty`, `occurredAtProperty`, which the compiler takes from `@AggregateId` and `@OccurredAt`), and
 * Wow's JSON must write each: the command's schema declares what it writes, a sender without the class sends what the
 * schema declares, and a node's body holds what it writes of the class. A property it writes and reads none of, a
 * computed id, is one: the command computes it, and the ref carries it.
 *
 * Whether Wow's JSON writes a property is Jackson's to say: a mark on any of its accessors (the getter, the field, the
 * setter, a creator parameter of the class being written, an interface's method, one inside an annotation that bundles
 * Jackson's), the nearer mark over the one it overrides, and the class's `@JsonIgnoreProperties`. The generation, which
 * has the classes loaded, asks Wow's JSON itself (its serializer's properties) and refuses a command whose class it
 * writes without one, naming it.
 */
internal object CommandBodyProperties {
    /**
     * Where the commands of [fragment]'s aggregates, of the classes [types] holds by schema key, name an `@AggregateId`
     * or `@OccurredAt` property Wow's JSON does not write: each by its command, its class, the mark and the property.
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
                    val written = written(type)
                    named.filterNot { (_, property) -> property in written }.forEach { (mark, property) ->
                        add("$label: its $mark property $property is not written by Wow's JSON")
                    }
                }
            }
        }
    }

    /** The failure of [problems]: each command, and what to do. */
    fun problem(problems: List<String>): String =
        "Commands whose bodies Wow's JSON writes without the property Wow reads their aggregate's id or their time " +
            "from: ${problems.joinToString("; ")}. Their schemas declare no such property, so a sender without the " +
            "class sends none: remove what leaves it out (a @JsonIgnore on any of its accessors, its setter's " +
            "included, or in an annotation that bundles one, or its name in @JsonIgnoreProperties), or mark a " +
            "property Wow's JSON writes."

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
}
