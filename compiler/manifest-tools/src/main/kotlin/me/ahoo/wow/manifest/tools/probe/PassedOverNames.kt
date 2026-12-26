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
import me.ahoo.wow.manifest.tools.model.WrittenModel
import me.ahoo.wow.manifest.tools.model.WrittenModels
import me.ahoo.wow.spi.json.StateJson
import tools.jackson.databind.JavaType
import me.ahoo.wow.manifest.tools.model.WrittenNode as Node

/**
 * The build's check that Jackson passes over no name that the Manifest says an event or a command reads, since what the log
 * or a timer holds under it, or a caller sends, is lost without a word, and no change of the class tells it (#10338,
 * #11000). It asks every command an aggregate decides, not those it schedules alone: a build sees neither that a timer
 * of an earlier one may hold the command, which the baseline tells, nor that another context schedules it. It stops on:
 * - an `@JsonIncludeProperties` list, the class's or that of the property holding it, that leaves out a former name
 *   (`@JsonAlias`) or any name of an `@JsonUnwrapped` member: 3.1 and 3.2 disagree on aliases and 3.1 drops unlisted
 *   unwrapped names;
 * - such a list on what takes any name, a map (on a property holding one or on the map's own class) or a class with an
 *   any-setter: it gets those of the list alone;
 * - a record with a former name as a property it ignores (`@JsonIgnore` on an accessor): 3.2 reads it, 3.1 does not;
 * - a class with an any-setter that ignores a property (`@JsonIgnore`) without listing it in `@JsonIgnoreProperties`:
 *   3.2 drops the name where 3.1 routes it to the any-setter;
 * - a former name (`@JsonAlias`) that the class also writes and does not read (a computed getter or `@JsonAppend`):
 *   writing both names causes replay to overwrite the property on 3.1 (and on 3.2 for non-creator properties).
 *
 * Versions differ on a former name the class gives up via `@JsonIgnoreProperties` too, which the Manifest records and
 * [EventRead][me.ahoo.wow.manifest.tools.compat.EventRead] refuses to change.
 */
internal object PassedOverNames {
    /** Fails, naming each, on such a name of an event or a command of [fragment], of the classes [types] holds by schema key. */
    fun refuse(fragment: Manifest, types: Map<String, Class<*>>, models: WrittenModels) {
        val found = (eventsOf(fragment, types) + commandsOf(fragment, types)).flatMap { (label, read) ->
            val model = models.of(read, StateJson.mapper, StateJson.mapper)
            val objects = ReachedObjects.readBackIn(model)
            val fromObjects = objects
                .filter { it.readsProperties && !UnheldEventMembers.isPlatform(it.type.rawClass) }
                .flatMap { of(it, model) }
            val fromMaps = mapsOf(model, objects)
                .filter { !UnheldEventMembers.isPlatform(it) && hasIncludedList(it) }
                .map { "the map ${it.name}, which gets no name but those of an $LIST: drop the list" }
            (fromObjects + fromMaps).distinct().map { "$label: $it" }
        }
        check(found.isEmpty()) {
            "Events or commands whose classes have names that Jackson passes over, or one version of it does, so that what " +
                "the log or a timer holds, or a caller sends, under them is lost without a word: ${found.joinToString("; ")}."
        }
    }

    private fun of(owner: Node.Object, model: WrittenModel): List<String> {
        val type = owner.type.rawClass
        val described = DescribedClass(type, StateJson.mapper)
        val listed = StateJson.mapper.deserializationConfig()
            .getDefaultPropertyInclusions(type, described.reading.classInfo)
        val lists = listOfNotNull(listed.included, owner.holderIncluded)
        val properties = described.readProperties
        // Of a record, Jackson describes a property it ignores too, which the model does not hold.
        val recordIgnored = properties.map { it.name }.filter { type.isRecord && owner.property(it) == null }
        val computed = model.writtenOf(owner)
            .filter {
                it.kind == Node.Placed.Kind.APPENDED || (it.property != null && it.property.read == null)
            }
            .mapTo(HashSet()) { it.name }
        val former = described.formerNames().flatMap { (property, names) ->
            val leftOut = names.filter { name -> lists.any { name !in it } }
            val remaining = names - leftOut
            leftOut.map { "'$it' of ${type.name}.$property, which an $LIST leaves out: name it there" } +
                remaining.intersect(recordIgnored).map {
                    "'$it' of ${type.name}.$property, which the record has as a property it ignores: drop that one"
                } +
                remaining.intersect(computed).map {
                    val fix = if (type.isRecord || owner.anySetter != null) {
                        "drop that getter"
                    } else {
                        "mark its getter @get:JsonIgnore or drop it"
                    }
                    "'$it' of ${type.name}.$property, which ${type.name} also writes and does not read: $fix"
                }
        }
        val unwrapped = if (lists.isNotEmpty()) unwrappedLeftOut(owner, model, lists) else emptyList()
        val hiddenByAnySetter = owner.anySetter?.let { hiddenBesideAnySetter(owner, type, described, it) }.orEmpty()
        val any = listOfNotNull("any-setter of ${type.name}".takeIf { owner.anySetter != null && lists.isNotEmpty() }) +
            properties.filter { holdsMap(it.primaryType) && described.listed(it) != null }
                .map { "map ${type.name}.${it.name}" }
        return former + unwrapped + hiddenByAnySetter +
            any.map { "the $it, which gets no name but those of an $LIST: drop the list" }
    }

    private fun unwrappedLeftOut(owner: Node.Object, model: WrittenModel, lists: List<Set<String>>): List<String> =
        model.writtenOf(owner)
            .filter { it.through.isNotEmpty() && it.property != null && it.property.read != null }
            .flatMap { placed ->
                val member = placed.property!!
                val innerType = placed.owner.type.rawClass
                (setOf(placed.name) + member.aliases)
                    .filter { name -> lists.any { name !in it } }
                    .map { "'$it' of ${innerType.name}.${member.name}, which an $LIST leaves out: name it there" }
            }

    private fun hiddenBesideAnySetter(
        owner: Node.Object,
        type: Class<*>,
        described: DescribedClass,
        setter: Class<*>,
    ): List<String> {
        val readConfig = StateJson.mapper.deserializationConfig()
        val writeConfig = StateJson.mapper.serializationConfig()
        fun ignoredOf(target: Class<*>, targetDescribed: DescribedClass): Set<String> {
            val readGivenUp = readConfig.getDefaultPropertyIgnorals(target, targetDescribed.reading.classInfo)
                .findIgnoredForDeserialization()
            val writeGivenUp = writeConfig.getDefaultPropertyIgnorals(target, targetDescribed.writing.classInfo)
                .findIgnoredForSerialization()
            return (targetDescribed.reading.ignoredPropertyNames - readGivenUp) +
                (targetDescribed.writing.ignoredPropertyNames - writeGivenUp)
        }
        val names = ignoredOf(type, described) +
            if (setter != type) ignoredOf(setter, DescribedClass(setter, StateJson.mapper)) else emptySet()
        return names.filter { owner.property(it) == null }.sorted().map { name ->
            "'$name' of ${type.name}, which the class ignores beside its any-setter without naming in " +
                "@JsonIgnoreProperties: drop it or name it in @JsonIgnoreProperties"
        }
    }

    private fun mapsOf(model: WrittenModel, objects: List<Node.Object>): Set<Class<*>> {
        val maps = LinkedHashSet<Class<*>>()
        fun collect(node: Node) {
            when (node) {
                is Node.Map -> {
                    maps += node.type.rawClass
                    collect(node.value)
                }
                is Node.Array -> collect(node.element)
                is Node.Reference -> collect(node.content)
                is Node.Union -> node.branches.forEach { collect(it.node) }
                else -> Unit
            }
        }
        collect(model.root)
        objects.forEach { owner -> owner.properties.forEach { collect(it.node) } }
        return maps
    }

    private fun hasIncludedList(type: Class<*>): Boolean {
        val described = DescribedClass(type, StateJson.mapper)
        return StateJson.mapper.deserializationConfig()
            .getDefaultPropertyInclusions(type, described.reading.classInfo).included != null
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
