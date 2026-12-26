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

package me.ahoo.wow.manifest.tools.probe

import me.ahoo.wow.manifest.Manifest
import me.ahoo.wow.manifest.tools.model.DescribedClass
import me.ahoo.wow.manifest.tools.model.WrittenModels
import me.ahoo.wow.spi.json.StateJson
import tools.jackson.databind.JavaType
import me.ahoo.wow.manifest.tools.model.WrittenNode as Node

/**
 * The build's check that Jackson passes over no name that the Manifest says an event or a command reads, since what the log
 * or a timer holds under it, or a caller sends, is lost without a word, and no change of the class tells it (#10338). It
 * asks every command an aggregate decides, not those it schedules alone: a build sees neither that a timer of an earlier
 * one may hold the command, which the baseline tells, nor that another context schedules it. It may where:
 * - an `@JsonIncludeProperties` list, the class's or that of the property holding it, leaves out a former name
 *   (`@JsonAlias`): 3.1 reads it, and 3.2 reads it into a property set after construction, not into a constructor's parameter;
 * - such a list is on what takes any name, a map or a class with an any-setter: it gets those of the list alone;
 * - a record has a former name as a property it ignores (`@JsonIgnore` on an accessor): 3.2 reads it, 3.1 does not.
 *
 * Versions differ on a former name the class gives up or computes too, but the Manifest says that, and each change of it is
 * refused ([EventRead][me.ahoo.wow.manifest.tools.compat.EventRead]).
 */
internal object PassedOverNames {
    /** Fails, naming each, on such a name of an event or a command of [fragment], of the classes [types] holds by schema key. */
    fun refuse(fragment: Manifest, types: Map<String, Class<*>>, models: WrittenModels) {
        val found = (eventsOf(fragment, types) + commandsOf(fragment, types)).flatMap { (label, read) ->
            models.of(read, StateJson.mapper, StateJson.mapper).objects
                .filter { it.readsProperties && !UnheldEventMembers.isPlatform(it.type.rawClass) }
                .flatMap(::of).distinct().map { "$label: $it" }
        }
        check(found.isEmpty()) {
            "Events or commands whose classes have names that Jackson passes over, or one version of it does, so that what " +
                "the log or a timer holds, or a caller sends, under them is lost without a word: ${found.joinToString("; ")}."
        }
    }

    private fun of(owner: Node.Object): List<String> {
        val type = owner.type.rawClass
        val described = DescribedClass(type, StateJson.mapper)
        val listed = StateJson.mapper.deserializationConfig()
            .getDefaultPropertyInclusions(type, described.reading.classInfo)
        val lists = listOfNotNull(listed?.included, owner.holderIncluded)
        val properties = described.readProperties
        // Of a record, Jackson describes a property it ignores too, which the model does not hold.
        val ignored = properties.map { it.name }.filter { type.isRecord && owner.property(it) == null }
        val former = described.formerNames().flatMap { (property, names) ->
            val leftOut = names.filter { name -> lists.any { name !in it } }
            leftOut.map { "'$it' of ${type.name}.$property, which an $LIST leaves out: name it there" } +
                (names - leftOut).intersect(ignored).map {
                    "'$it' of ${type.name}.$property, which the record has as a property it ignores: drop that one"
                }
        }
        val any = listOfNotNull("any-setter of ${type.name}".takeIf { owner.anySetter != null && lists.isNotEmpty() }) +
            properties.filter { holdsMap(it.primaryType) && described.listed(it) != null }
                .map { "map ${type.name}.${it.name}" }
        return former + any.map { "the $it, which gets no name but those of an $LIST: drop the list" }
    }

    private fun holdsMap(type: JavaType): Boolean = type.isMapLikeType || type.contentType?.let(::holdsMap) == true

    private const val LIST = "@JsonIncludeProperties list"
}

/** Each event of [fragment] as a failure names it, with its class, of those [types] holds by schema key. */
internal fun eventsOf(fragment: Manifest, types: Map<String, Class<*>>): List<Pair<String, Class<*>>> =
    fragment.contexts.flatMap { context ->
        context.aggregates.flatMap { aggregate ->
            aggregate.events.mapNotNull { event ->
                types[Manifest.schemaKey(event.schema)]
                    ?.let { "${context.name}.${aggregate.name} event ${event.name} (${it.name})" to it }
            }
        }
    }

/** Each command an aggregate of [fragment] decides itself, as [eventsOf] gives the events. */
private fun commandsOf(fragment: Manifest, types: Map<String, Class<*>>): List<Pair<String, Class<*>>> =
    fragment.contexts.flatMap { context ->
        context.aggregates.flatMap { aggregate ->
            aggregate.commands.filter { !it.mounted && !it.system }.mapNotNull { command ->
                types[Manifest.schemaKey(command.schema)]
                    ?.let { "${context.name}.${aggregate.name} command ${command.name} (${it.name})" to it }
            }
        }
    }
