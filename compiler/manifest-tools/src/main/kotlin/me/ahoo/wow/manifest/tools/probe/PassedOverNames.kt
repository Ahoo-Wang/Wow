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
import tools.jackson.databind.DeserializationConfig
import tools.jackson.databind.JavaType
import tools.jackson.databind.introspect.AccessorNamingStrategy
import tools.jackson.databind.introspect.AnnotatedClass
import tools.jackson.databind.introspect.AnnotatedMember
import tools.jackson.databind.introspect.AnnotatedMethod
import tools.jackson.databind.introspect.VisibilityChecker
import java.util.Collections
import java.util.IdentityHashMap
import me.ahoo.wow.manifest.tools.model.WrittenNode as Node

/**
 * The build's check that Jackson passes over no name that the Manifest says an event or a command reads, since what the log
 * or a timer holds under it, or a caller sends, is lost without a word, and no change of the class tells it (#10338,
 * #11000). It asks every command an aggregate decides, not those it schedules alone: a build sees neither that a timer
 * of an earlier one may hold the command, which the baseline tells, nor that another context schedules it. It stops on:
 * - an `@JsonIncludeProperties` list, the class's or that of the property holding it, that leaves out a former name
 *   (`@JsonAlias`) or any name of a read `@JsonUnwrapped` member: 3.1 and 3.2 disagree on aliases and 3.1 drops
 *   unlisted unwrapped names;
 * - such a list on what takes any name, a map (on a property holding one or on the map's own class) or a class with an
 *   any-setter (including an unwrapped one): it gets those of the list alone;
 * - a record with a former name as a property it ignores (`@JsonIgnore` on an accessor): 3.2 reads it, 3.1 does not;
 * - a class (or its builder) with an any-setter that ignores a property (`@JsonIgnore`) without listing it in
 *   `@JsonIgnoreProperties`: 3.1 and 3.2 disagree on whether the name is dropped or routed to the any-setter;
 * - a former name (`@JsonAlias`, including on an unwrapped member) that the class also writes and does not read (a
 *   computed getter, a computed unwrapped member, or `@JsonAppend`): writing both names causes replay to overwrite the
 *   property on 3.1 (and on 3.2 for non-creator properties).
 *
 * Versions differ on a former name the class gives up via `@JsonIgnoreProperties` too, which the Manifest records and
 * [EventRead][me.ahoo.wow.manifest.tools.compat.EventRead] refuses to change.
 */
internal object PassedOverNames {
    private data class UnreadWritten(
        val name: String,
        val appended: Boolean,
        val ownerType: Class<*>,
        val hasAnySetter: Boolean,
    )

    private data class UnwrappedMember(
        val ownerType: Class<*>,
        val property: String,
        val wireName: String,
        val aliases: Set<String>,
    )

    /** Fails, naming each, on such a name of an event or a command of [fragment], of the classes [types] holds by schema key. */
    fun refuse(fragment: Manifest, types: Map<String, Class<*>>, models: WrittenModels) {
        val found = (eventsOf(fragment, types) + commandsOf(fragment, types)).flatMap { (label, read) ->
            val model = models.of(read, StateJson.mapper, StateJson.mapper)
            val fromObjects = ReachedObjects.readBackIn(model)
                .filter { it.readsProperties && !UnheldEventMembers.isPlatform(it.type.rawClass) }
                .flatMap { of(it, model) }
            val fromMaps = MapWalk(model).maps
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
        val unread = unreadWrittenOf(owner, model)
        val unwrapped = readUnwrappedOf(owner, model)
        val former = ownFormerProblems(type, described, lists, recordIgnored, unread) +
            unwrappedFormerComputed(unwrapped.members, unread)
        val unwrappedListed = if (lists.isNotEmpty()) unwrappedLeftOut(unwrapped, lists) else emptyList()
        val hiddenByAnySetter =
            if (owner.anySetter != null) hiddenBesideAnySetter(owner, type, described) else emptyList()
        val any = listOfNotNull("any-setter of ${type.name}".takeIf { owner.anySetter != null && lists.isNotEmpty() }) +
            properties.filter { holdsMap(it.primaryType) && described.listed(it) != null }
                .map { "map ${type.name}.${it.name}" }
        return former + unwrappedListed + hiddenByAnySetter +
            any.map { "the $it, which gets no name but those of an $LIST: drop the list" }
    }

    private fun unreadWrittenOf(owner: Node.Object, model: WrittenModel): Map<String, UnreadWritten> =
        model.writtenOf(owner).mapNotNull { placed ->
            when {
                placed.kind == Node.Placed.Kind.APPENDED -> UnreadWritten(
                    placed.name,
                    appended = true,
                    ownerType = placed.owner.type.rawClass,
                    hasAnySetter = placed.owner.anySetter != null,
                )
                placed.property != null && (placed.property.read == null || placed.through.any { it.read == null }) -> {
                    val unreadThrough = placed.through.firstOrNull { it.read == null }
                    val holder = unreadThrough?.owner ?: placed.owner.type.rawClass
                    val holderOpen = if (unreadThrough != null) {
                        unreadThrough.owner == owner.type.rawClass && owner.anySetter != null
                    } else {
                        placed.owner.anySetter != null
                    }
                    UnreadWritten(placed.name, appended = false, ownerType = holder, hasAnySetter = holderOpen)
                }
                else -> null
            }
        }.associateBy { it.name }

    private fun ownFormerProblems(
        type: Class<*>,
        described: DescribedClass,
        lists: List<Set<String>>,
        recordIgnored: List<String>,
        unread: Map<String, UnreadWritten>,
    ): List<String> = described.formerNames().flatMap { (property, names) ->
        val leftOut = names.filter { name -> lists.any { name !in it } }
        val remaining = names - leftOut
        leftOut.map { "'$it' of ${type.name}.$property, which an $LIST leaves out: name it there" } +
            remaining.intersect(recordIgnored).map {
                "'$it' of ${type.name}.$property, which the record has as a property it ignores: drop that one"
            } +
            remaining.mapNotNull { name ->
                unread[name]?.let { writtenConflict(type, property, name, it) }
            }
    }

    private fun unwrappedFormerComputed(
        members: List<UnwrappedMember>,
        unread: Map<String, UnreadWritten>,
    ): List<String> = members.flatMap { member ->
        member.aliases.mapNotNull { alias ->
            unread[alias]?.let { writtenConflict(member.ownerType, member.property, alias, it) }
        }
    }

    private fun writtenConflict(
        propertyOwner: Class<*>,
        property: String,
        alias: String,
        written: UnreadWritten,
    ): String {
        val fix = when {
            written.appended -> "drop or rename the @JsonAppend attribute"
            written.ownerType.isRecord || written.hasAnySetter -> "drop that getter"
            else -> "mark its getter @get:JsonIgnore or drop it"
        }
        return "'$alias' of ${propertyOwner.name}.$property, which ${written.ownerType.name} also writes and does not " +
            "read: $fix"
    }

    private class ReadUnwrapped(val members: List<UnwrappedMember>, val anySetters: List<Class<*>>)

    private fun readUnwrappedOf(owner: Node.Object, model: WrittenModel): ReadUnwrapped {
        val members = mutableListOf<UnwrappedMember>()
        val anySetters = mutableListOf<Class<*>>()
        val seen = Collections.newSetFromMap(IdentityHashMap<Node.Object, Boolean>())
        fun collect(current: Node.Object, prefix: String, suffix: String, pathWritten: Boolean) {
            current.properties.filter { it.unwrapped != null && it.read != null }.forEach { prop ->
                val unwrapping = checkNotNull(prop.unwrapped)
                val inner = model.objectOf(prop.node) ?: return@forEach
                if (!seen.add(inner)) return@forEach
                val nextPrefix = prefix + unwrapping.prefix
                val nextSuffix = unwrapping.suffix + suffix
                val nextWritten = pathWritten && prop.written
                if (inner.anySetter != null) anySetters += inner.type.rawClass
                inner.properties.filter { it.unwrapped == null && it.read != null }.forEach { member ->
                    val wireName = if (nextWritten && member.written) {
                        member.name
                    } else {
                        nextPrefix + member.name + nextSuffix
                    }
                    members += UnwrappedMember(inner.type.rawClass, member.name, wireName, member.aliases)
                }
                collect(inner, nextPrefix, nextSuffix, nextWritten)
            }
        }
        collect(owner, "", "", pathWritten = true)
        return ReadUnwrapped(members, anySetters)
    }

    private fun unwrappedLeftOut(unwrapped: ReadUnwrapped, lists: List<Set<String>>): List<String> =
        unwrapped.anySetters.map {
            "the any-setter of ${it.name}, which gets no name but those of an $LIST: drop the list"
        } + unwrapped.members.flatMap { member ->
            (setOf(member.wireName) + member.aliases)
                .filter { name -> lists.any { name !in it } }
                .map {
                    "'$it' of ${member.ownerType.name}.${member.property}, which an $LIST leaves out: name it there"
                }
        }

    private data class IgnoralTarget(
        val type: Class<*>,
        val classInfo: AnnotatedClass,
        val baseIgnored: Set<String>,
        val naming: AccessorNamingStrategy,
    )

    private fun hiddenBesideAnySetter(owner: Node.Object, type: Class<*>, described: DescribedClass): List<String> {
        val readConfig = StateJson.mapper.deserializationConfig()
        val target = ignoralTargetOf(readConfig, owner, type, described)
        val givenUp = readConfig.getDefaultPropertyIgnorals(target.type, target.classInfo)
            .findIgnoredForDeserialization()
        val names = (target.baseIgnored + ignoredVisibleNames(readConfig, target)) - givenUp
        return names.filter { owner.property(it) == null }.sorted().map { name ->
            "'$name' of ${target.type.name}, which the class ignores beside its any-setter without naming in " +
                "@JsonIgnoreProperties: drop it or name it in @JsonIgnoreProperties"
        }
    }

    private fun ignoralTargetOf(
        readConfig: DeserializationConfig,
        owner: Node.Object,
        type: Class<*>,
        described: DescribedClass,
    ): IgnoralTarget {
        val introspector = readConfig.annotationIntrospector
        val reading = StateJson.mapper._deserializationContext()
        val built = reading.introspectBeanDescription(owner.type)
        val readAs = introspector.refineDeserializationType(readConfig, built.classInfo, owner.type)
        val readAsDesc = if (readAs == owner.type) built else reading.introspectBeanDescription(readAs)
        val builder = introspector.findPOJOBuilder(readConfig, readAsDesc.classInfo)
        if (builder != null) {
            val builderDesc = reading.introspectBeanDescriptionForBuilder(reading.constructType(builder), readAsDesc)
            return IgnoralTarget(
                builder,
                builderDesc.classInfo,
                builderDesc.ignoredPropertyNames,
                readConfig.accessorNaming.forBuilder(readConfig, builderDesc.classInfo, readAsDesc),
            )
        }
        val targetType = checkNotNull(owner.anySetter)
        val targetDesc = if (targetType == type) described else DescribedClass(targetType, StateJson.mapper)
        return IgnoralTarget(
            targetType,
            targetDesc.reading.classInfo,
            targetDesc.reading.ignoredPropertyNames + targetDesc.writing.ignoredPropertyNames,
            readConfig.accessorNaming.forPOJO(readConfig, targetDesc.reading.classInfo),
        )
    }

    private class PropertyAccessors {
        var ignored: Boolean = false
        var visible: Boolean = false
        val explicitNames = LinkedHashSet<String>()
    }

    private fun ignoredVisibleNames(config: DeserializationConfig, target: IgnoralTarget): Set<String> {
        val introspector = config.annotationIntrospector
        val visibility = config.getDefaultVisibilityChecker(target.type, target.classInfo)
        val byImplicit = LinkedHashMap<String, PropertyAccessors>()
        fun record(implicitName: String, explicitName: String?, member: AnnotatedMember, isVisible: Boolean) {
            val acc = byImplicit.getOrPut(implicitName, ::PropertyAccessors)
            if (introspector.hasIgnoreMarker(config, member)) acc.ignored = true
            if (isVisible) acc.visible = true
            if (explicitName != null) acc.explicitNames += explicitName
        }
        target.classInfo.fields().filter { !isSpecialMember(config, it) }.forEach { field ->
            val explicitName = explicitNameOf(config, field)
            record(field.name, explicitName, field, explicitName != null || visibility.isFieldVisible(field))
        }
        target.classInfo.memberMethods().filter { !isSpecialMember(config, it) }.forEach { method ->
            methodAccessorOf(config, target.naming, visibility, method)?.let { acc ->
                record(acc.first, acc.second, method, acc.third)
            }
        }
        return byImplicit.entries.filter { (_, acc) -> acc.ignored && acc.visible }
            .flatMapTo(LinkedHashSet()) { (implicitName, acc) ->
                acc.explicitNames.ifEmpty { listOf(implicitName) }
            }
    }

    /**
     * Special members that Jackson does not treat as properties during deserialization. Note: Jackson 3.1 still sees
     * `@JsonAnyGetter` methods during deserialization (dropping their name when the matching field carries
     * `@JsonIgnore` while 3.2 routes it to the any-setter), so `@JsonAnyGetter` is intentionally not excluded.
     */
    private fun isSpecialMember(config: DeserializationConfig, member: AnnotatedMember): Boolean {
        val introspector = config.annotationIntrospector
        return introspector.hasAnySetter(config, member) == true ||
            introspector.hasAsValue(config, member) == true ||
            introspector.hasAsKey(config, member) == true
    }

    private fun explicitNameOf(config: DeserializationConfig, member: AnnotatedMember): String? {
        val introspector = config.annotationIntrospector
        val name = introspector.findNameForDeserialization(config, member)
            ?: introspector.findNameForSerialization(config, member)
        return name?.simpleName?.ifEmpty { null }
    }

    private fun methodAccessorOf(
        config: DeserializationConfig,
        naming: AccessorNamingStrategy,
        visibility: VisibilityChecker,
        method: AnnotatedMethod,
    ): Triple<String, String?, Boolean>? {
        val explicitName = explicitNameOf(config, method)
        return when {
            method.parameterCount == 0 && method.rawReturnType != Void.TYPE ->
                getterImplicitName(config, naming, method)?.let { name ->
                    val visible = explicitName != null ||
                        visibility.isGetterVisible(method) ||
                        visibility.isIsGetterVisible(method)
                    Triple(name, explicitName, visible)
                }
            method.parameterCount == 1 ->
                mutatorImplicitName(config, naming, method)?.let { name ->
                    Triple(name, explicitName, explicitName != null || visibility.isSetterVisible(method))
                }
            else -> null
        }
    }

    private fun getterImplicitName(
        config: DeserializationConfig,
        naming: AccessorNamingStrategy,
        method: AnnotatedMethod,
    ): String? = config.annotationIntrospector.findImplicitPropertyName(config, method)
        ?: naming.findNameForRegularGetter(method, method.name)
        ?: naming.findNameForIsGetter(method, method.name)

    private fun mutatorImplicitName(
        config: DeserializationConfig,
        naming: AccessorNamingStrategy,
        method: AnnotatedMethod,
    ): String? = config.annotationIntrospector.findImplicitPropertyName(config, method)
        ?: naming.findNameForMutator(method, method.name)

    private class MapWalk(private val model: WrittenModel) {
        val maps = LinkedHashSet<Class<*>>()
        private val seen = Collections.newSetFromMap(IdentityHashMap<Node.Object, Boolean>())
        private val wrapped = EnteredValues()

        init {
            visit(model.root, null)
        }

        private fun visit(node: Node, property: Node.Property?) {
            when (node) {
                is Node.Bean -> visitObject(model.objectOf(node))
                is Node.Object -> visitObject(node)
                is Node.Array -> visit(node.element, property)
                is Node.Map -> visitMap(node, property)
                is Node.Reference -> visit(node.content, property)
                is Node.Union -> node.branches.forEach { visit(it.node, property) }
                is Node.Declared -> visitDeclared(node, property)
                is Node.Scalar, is Node.Enum, is Node.Tree, is Node.Unknown -> Unit
            }
        }

        private fun visitObject(owner: Node.Object) {
            if (!seen.add(owner) || !owner.readsProperties) return
            owner.properties.filter { it.read != null && !it.readWhole }.forEach { visit(it.node, it) }
            WrappedValues.readBackEntryOf(model, owner)?.let { visit(it, null) }
        }

        private fun visitMap(node: Node.Map, property: Node.Property?) {
            maps += node.type.rawClass
            visit(node.value, property)
        }

        private fun visitDeclared(node: Node.Declared, property: Node.Property?) {
            if (wrapped.enter(node) && WrappedValues.isReadBack(node, property)) {
                WrappedValues.insideOf(model, node)?.let { visit(it, null) }
            }
        }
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
