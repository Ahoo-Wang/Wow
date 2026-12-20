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

import me.ahoo.wow.manifest.Manifest
import me.ahoo.wow.spi.json.CommandBodyJson
import me.ahoo.wow.spi.json.WowJson

/**
 * The properties of a command's body Wow reads its aggregate's id and the time it records from (#7672). The Manifest
 * names them (`idProperty`, `occurredAtProperty`, which the compiler takes from `@AggregateId` and `@OccurredAt`), and
 * the witness is the two writers Wow reads them through, asked themselves with the class loaded:
 *
 * - the body a node writes ([CommandBodyJson], which writes what the class reads, a write-only property included):
 *   every node reads a stored or write-only id from it, and a forward or a command topic carries it, so the command a
 *   peer reads back holds a stored or write-only time;
 * - Wow's JSON ([WowJson], which writes a computed property too): a node that sends a command reads a computed id from
 *   it, and the command's ref carries it; a computed time the command computes on each node. A stored time it alone
 *   writes, one the class does not read (`@JsonIgnoreProperties(allowGetters = true)`), is not carried: the body a
 *   node writes leaves it out, so a command forwarded to its owner records the owner's clock (#7705). Jackson's
 *   description tells the two apart by the field behind the property, which a computed one has none of.
 *
 * Each writer is asked by its own serializer ([CommandBodyJson.properties], with `WowJson`'s mapper for Wow's JSON),
 * which a test holds to what it writes of an instance. Where a writer cannot say a class's properties from the class
 * (a class-level serializer of its own, `@JsonValue`, `@JsonAnyGetter`, a value class), the generation does not
 * refuse: unknown passes. A delegating creator's class is written whole, and both writers still say its properties.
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
                        command.occurredAtProperty?.let { OCCURRED_AT to it },
                    )
                    // A writer that cannot say the class's properties from the class (a class-level serializer of its
                    // own, @JsonValue, @JsonAnyGetter, a value class) leaves it unknown, and unknown passes.
                    val body = CommandBodyJson.properties(type) ?: return@forEach
                    val wow = CommandBodyJson.properties(type, WowJson.mapper) ?: return@forEach
                    named.filterNot { (_, property) -> property in body }.forEach { (mark, property) ->
                        val what = "$label: its $mark property $property"
                        when {
                            property !in wow -> add("$what is written neither by a node's body nor by Wow's JSON")
                            mark == OCCURRED_AT && stored(type, property) -> add(
                                "$what is stored, and only Wow's JSON writes it: the body a node writes leaves it " +
                                    "out, so a command forwarded to its owner records the owner's clock",
                            )
                        }
                    }
                }
            }
        }
    }

    /**
     * Whether Wow's JSON writes [property] of [type] from a field behind it, a stored value, as Jackson's description
     * of the class has it; a computed property has none.
     */
    private fun stored(type: Class<*>, property: String): Boolean {
        val config = WowJson.mapper.serializationConfig()
        val introspector = config.classIntrospectorInstance()
        val javaType = config.constructType(type)
        return introspector.introspectForSerialization(javaType, introspector.introspectClassAnnotations(javaType))
            .findProperties().any { it.name == property && it.hasField() }
    }

    private const val OCCURRED_AT = "@OccurredAt"

    /** The failure of [problems]: each command, and what to do. */
    fun problem(problems: List<String>): String =
        "Commands whose bodies hold no property Wow reads their aggregate's id or their time from: " +
            "${problems.joinToString("; ")}. Neither the body a node writes nor Wow's JSON writes it, so no node or peer " +
            "reads a value of it: remove what leaves it out (a @JsonIgnore on any of its accessors, its setter's " +
            "included, or in an annotation that bundles one, or its name in @JsonIgnoreProperties), or mark a " +
            "property Wow's JSON writes. A stored @OccurredAt must be one the class reads, which the body a node " +
            "writes carries (not in @JsonIgnoreProperties(allowGetters = true)), or computed."
}
