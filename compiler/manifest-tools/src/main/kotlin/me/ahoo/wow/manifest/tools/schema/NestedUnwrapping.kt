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

import me.ahoo.wow.manifest.tools.probe.WrittenTypes
import me.ahoo.wow.spi.json.StateJson
import tools.jackson.databind.introspect.BeanPropertyDefinition
import tools.jackson.databind.util.NameTransformer

/**
 * The build's check of an unwrapped member, `@JsonUnwrapped` with a `prefix` or a `suffix`, whose type unwraps a
 * member of its own (#7439). Wow's JSON (Jackson 3.2) writes that inner member's properties with the inner member's
 * prefix alone and reads them with both: a state, an event or a command of such a type does not read back what Wow
 * wrote of it (a snapshot is refused, an event's body or a forwarded or scheduled command fails to read, a nullable
 * value is read as null), and its schema, which describes what is read, is not what is stored, mask paths included. No
 * form of it is one Wow's JSON both writes and reads, so the build refuses it ([problems]), naming where, and the ways
 * out: the prefix or suffix on the inner member alone, or the inner value held as a property. A service route's
 * response is refused too (#7458): Jackson writes it, so its schema would name properties it is never sent with; a
 * route's request is read, by the names its schema gives, and is described so.
 *
 * Each member is read as Jackson serializes it ([NameTransformer] of its merged annotations, `@get:`, `@field:` and a
 * constructor parameter's alike), through what Wow's state mapper writes of the payloads ([WrittenTypes]).
 */
internal object NestedUnwrapping {
    /** Where the classes [roots] write such a member, each by its path, the member and the member its type unwraps. */
    fun problems(roots: Collection<Class<*>>): List<String> = buildList {
        val seen = HashSet<Class<*>>()
        val walk = WrittenTypes { step ->
            inspect(step.type, step.path, seen) { add(it) }
            false
        }
        roots.distinct().forEach(walk::walk)
    }.distinct()

    /** The failure of [problems]: each place, and the two ways out. */
    fun problem(problems: List<String>): String =
        "Unwrapped members whose type unwraps one of its own, which Wow's JSON writes without the outer prefix or " +
            "suffix and reads with it, so the value does not read back: ${problems.joinToString("; ")}. Put the " +
            "prefix or suffix on the inner member alone, or hold the inner value as a property (no @JsonUnwrapped)."

    /**
     * The unwrapped members of [type], and through each, those of its own type, which Wow's JSON writes as [type]'s:
     * one with a prefix or a suffix whose type unwraps a member is [found].
     */
    private fun inspect(type: Class<*>, path: String, seen: MutableSet<Class<*>>, found: (String) -> Unit) {
        if (!seen.add(type)) return
        unwrapped(type).forEach { (member, transformer) ->
            val held = member.rawPrimaryType
            val inner = unwrapped(held).firstOrNull()
            if (transformer != NameTransformer.NOP && inner != null) {
                found("$path.${member.name} (${type.name}#${member.name} unwraps ${held.name}#${inner.first.name})")
            }
            inspect(held, "$path.${member.name}", seen, found)
        }
    }

    /** The members of [type] Wow's JSON writes unwrapped, each with its prefix and suffix as one transformer. */
    private fun unwrapped(type: Class<*>): List<Pair<BeanPropertyDefinition, NameTransformer>> {
        val config = StateJson.mapper.serializationConfig()
        val javaType = StateJson.mapper.constructType(type)
        val introspector = config.classIntrospectorInstance()
        val description = introspector.introspectForSerialization(
            javaType,
            introspector.introspectClassAnnotations(javaType),
        )
        return description.findProperties().mapNotNull { property ->
            val accessor = property.accessor ?: return@mapNotNull null
            config.annotationIntrospector.findUnwrappingNameTransformer(config, accessor)?.let { property to it }
        }
    }
}
