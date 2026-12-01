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
import me.ahoo.wow.spi.json.CommandBodyJson
import me.ahoo.wow.spi.json.WowJson
import tools.jackson.databind.BeanProperty
import tools.jackson.databind.JavaType
import tools.jackson.databind.jsonFormatVisitors.JsonFormatVisitorWrapper
import tools.jackson.databind.jsonFormatVisitors.JsonObjectFormatVisitor

/**
 * The properties of a command's body Wow reads its aggregate's id and the time it records from (#7672). The Manifest
 * names them (`idProperty`, `occurredAtProperty`, which the compiler takes from `@AggregateId` and `@OccurredAt`), and
 * the witness is the two writers Wow reads them through, asked themselves with the class loaded:
 *
 * - the body a node writes ([CommandBodyJson], which writes what the class reads, a write-only property included):
 *   every node reads a stored or write-only id from it, and a forward or a command topic carries it, so the command a
 *   peer reads back holds a stored or write-only time;
 * - Wow's JSON ([WowJson], which writes a computed property too): a node that sends a command reads a computed id from
 *   it, and the command's ref carries it; a computed time the command computes on each node.
 *
 * A property neither writes has no value a node or a peer can read: an ignored one (a `@JsonIgnore` on any of its
 * accessors, its setter's included, one inside an annotation that bundles Jackson's, or its name in the class's
 * `@JsonIgnoreProperties`), as Jackson decides it. The generation refuses such a command, naming it.
 */
internal object CommandBodyProperties {
    /**
     * Where the commands of [fragment]'s aggregates, of the classes [types] holds by schema key, name an `@AggregateId`
     * or `@OccurredAt` property neither writer writes: each by its command, its class, the mark and the property.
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
                    val written = CommandBodyJson.properties(type) + written(type)
                    named.filterNot { (_, property) -> property in written }.forEach { (mark, property) ->
                        val what = "its $mark property $property"
                        add("$label: $what is written neither by a node's body nor by Wow's JSON")
                    }
                }
            }
        }
    }

    /** The failure of [problems]: each command, and what to do. */
    fun problem(problems: List<String>): String =
        "Commands whose bodies hold no property Wow reads their aggregate's id or their time from: " +
            "${problems.joinToString("; ")}. Neither the body a node writes nor Wow's JSON writes it, so no node or peer " +
            "reads a value of it: remove what leaves it out (a @JsonIgnore on any of its accessors, its setter's " +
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
