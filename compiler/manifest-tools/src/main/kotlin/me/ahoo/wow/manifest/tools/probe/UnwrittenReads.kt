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
import me.ahoo.wow.manifest.tools.model.WrittenModel
import me.ahoo.wow.manifest.tools.model.WrittenModels
import me.ahoo.wow.manifest.tools.model.WrittenShapes
import me.ahoo.wow.manifest.tools.model.attempt
import me.ahoo.wow.manifest.tools.model.readKindOf
import me.ahoo.wow.spi.json.CommandBodyJson
import me.ahoo.wow.spi.json.StateJson
import me.ahoo.wow.spi.json.WowJson
import tools.jackson.databind.JavaType
import tools.jackson.databind.deser.SettableBeanProperty
import tools.jackson.databind.deser.bean.BeanDeserializerBase
import tools.jackson.databind.deser.bean.BuilderBasedDeserializer
import tools.jackson.databind.deser.impl.ObjectIdValueProperty
import tools.jackson.databind.json.JsonMapper
import tools.jackson.databind.util.NameTransformer
import java.lang.reflect.Modifier
import java.util.Collections
import java.util.IdentityHashMap
import me.ahoo.wow.manifest.tools.model.WrittenNode as Node

/**
 * The build's check that a payload's class reads only what its writer writes (#7684, #7702, #7850): a value the class
 * reads, which its writer leaves out, is lost wherever the payload is written and read again, silently when it may be
 * null, and a required one fails to read there. The rule is one, its writer passed in ([Writer]):
 *
 * - a command's body, which Wow writes again from its object on every hop it makes (a forward, the command topic, a
 *   peer's relay, a saga's or a timer's command, a schedule), by [CommandBodyJson], which writes what the class reads,
 *   a write-only property included;
 * - an event, which the log holds as Wow's JSON writes it ([StateJson]), and a write-only value is in none of it;
 * - a state, which Wow's JSON writes the same way in its snapshot, the state a node shares and a state event's state
 *   (#9078, #9143), whatever default the class gives the value: a decide function on a state loaded from a snapshot
 *   would read the default, not the value its events set. Only a managed back reference is not refused: its reader
 *   sets it from the object that holds it, whatever the JSON holds.
 *
 * So a write-only property travels on a command and is refused on an event and on a state, by the same rule. What the class reads
 * and what Wow's JSON writes of it is the model of the payload ([WrittenModel], one walk of each in a run through
 * [WrittenModels]): a constructor parameter, a setter, a field, a getter-only collection or map (`SETTERLESS`), a
 * builder's property, and the entries of a `@JsonAnySetter`. Every value the payload's JSON holds is held to the same
 * rule: a property's, an unwrapped value's properties in its owner's place, a container's elements and values, a
 * reference's content, a polymorphic value's branches, and (on commands) values behind write-only properties.
 */
internal object UnwrittenReads {
    /**
     * A payload's writer: the [payloads] it writes, its [writerName], the [reader] that reads them back, what it writes
     * of an object ([written]), and why a value it leaves out is lost, with the ways out ([consequence]).
     */
    enum class Writer(
        val payloads: String,
        val writerName: String,
        val reader: JsonMapper,
        val consequence: String,
    ) {
        COMMAND_BODY(
            "Commands",
            "the body a node writes",
            WowJson.mapper,
            "Wow writes a command again from its object on every hop it makes (a forward, the command topic, a " +
                "peer's relay, a saga's or a timer's command, a schedule), so such a value is lost there: one that " +
                "may be null reads as null, and a required one fails to read. Keep the value in a property the " +
                "class writes (a val, write-only if it is a secret), or @JsonIgnore it with a default its class " +
                "gives if it is no part of the command",
        ) {
            override fun written(owner: Node.Object): Set<String>? = CommandBodyJson.properties(owner.type.rawClass)
        },
        WOW_JSON(
            "Events",
            "Wow's JSON",
            StateJson.mapper,
            "The log holds what Wow's JSON writes of an event, and a write-only value is in none of it, so such a " +
                "value is lost at the append: one that may be null reads back as null, and a required one stops the " +
                "aggregate from loading and its consumers from reading the event. Keep the value in a property Wow's " +
                "JSON writes (a val, not write-only), or derive it as a computed getter",
        ) {
            override fun written(owner: Node.Object): Set<String> =
                owner.properties.filter { it.written }.mapTo(HashSet()) { it.name } +
                    listOfNotNull(owner.open?.anyGetter) +
                    owner.open?.appended.orEmpty()
        },
        SNAPSHOT(
            "States",
            "Wow's JSON",
            StateJson.mapper,
            "Wow's JSON writes a state, in its snapshot, the state a node shares and a state event's state, and a " +
                "value it writes under no name the class reads it by is in none of it (a write-only one, a private " +
                "one, an internal one, which Kotlin writes under a mangled name such as region\$module, one only a " +
                "constructor parameter or a setter reads), so such a value is lost wherever the state is read again, " +
                "whatever default the class gives it: a decide function on a state loaded from a snapshot reads the " +
                "default, not the value its events set; one of no default that may be null reads back as null, and " +
                "a required one fails to read, so the snapshot is never used and every load replays the log. Keep " +
                "the value in a property Wow's JSON writes under the name the class reads (public, not " +
                "write-only); a secret stays stored and is masked where it is read: mark it @Sensitive",
        ) {
            override fun written(owner: Node.Object): Set<String>? = WOW_JSON.written(owner)

            // Only a back reference's reader sets it from the object that holds it, not a forward managed reference (#9180).
            override fun loses(property: Node.Property): Boolean = super.loses(property) && !property.backReference
        },
        ;

        /**
         * Whether a value this writer leaves out, which the class reads as [property], is refused: every one but one
         * a written property's setter sets again ([Node.Property.setAgain]), and a managed back reference on a state.
         */
        open fun loses(property: Node.Property): Boolean = !property.setAgain

        /**
         * The names this writer writes of [owner]: of its class, for the body a node writes; of the object at its
         * position, for Wow's JSON. Null when it cannot say them (an any-getter's entries beside them).
         */
        abstract fun written(owner: Node.Object): Set<String>?
    }

    /** A value [writer] leaves out, at its payload's [label]: the path to it and what reads it. */
    data class Problem(val writer: Writer, val label: String, val what: String) {
        override fun toString(): String = "$label: $what"
    }

    /**
     * Where the commands, the events and the states of [fragment], of the classes [types] holds by schema key, read a
     * value their writer leaves out, by the models of this run ([models]).
     */
    fun problems(fragment: Manifest, types: Map<String, Class<*>>, models: WrittenModels): List<Problem> = buildList {
        fun check(payload: String, schema: String, writer: Writer) {
            val type = types[Manifest.schemaKey(schema)] ?: return
            addAll(problems("$payload (${type.name})", type, writer, models))
        }

        fun check(owner: String, kind: String, name: String, schema: String, writer: Writer) =
            check("$owner $kind $name", schema, writer)
        fragment.contexts.forEach { context ->
            context.commands.forEach { check(context.name, "command", it.name, it.schema, Writer.COMMAND_BODY) }
            context.aggregates.forEach { aggregate ->
                val owner = "${context.name}.${aggregate.name}"
                check("$owner state", aggregate.state.schema, Writer.SNAPSHOT)
                aggregate.commands.forEach { check(owner, "command", it.name, it.schema, Writer.COMMAND_BODY) }
                aggregate.events.forEach { check(owner, "event", it.name, it.schema, Writer.WOW_JSON) }
            }
        }
    }

    /**
     * Where [root], a payload [writer] writes, labelled [label], and each value it holds read a value [writer] leaves
     * out: each object once, at the first path that reaches it.
     */
    fun problems(
        label: String,
        root: Class<*>,
        writer: Writer,
        models: WrittenModels,
    ): List<Problem> = Walk(writer).also { it.walk(models.of(root, StateJson.mapper, writer.reader), "") }
        .found.map { Problem(writer, label, it) }

    /** The failure of [problems]: for each writer, its payloads and why, then what to do. */
    fun problem(problems: List<Problem>): String =
        problems.groupBy { it.writer }.entries.joinToString(" ") { (writer, found) ->
            "${writer.payloads} whose classes read a value ${writer.writerName} leaves out: " +
                "${found.joinToString("; ")}. ${writer.consequence}; an @JsonAnySetter needs an @JsonAnyGetter that " +
                "gives its entries."
        }

    /** One payload's walk of its model, each object checked once at the first path that reaches it. */
    private class Walk(private val writer: Writer) {
        val found = mutableListOf<String>()

        private val walked = HashSet<Pair<WrittenModel, Int>>()
        private val checked = Collections.newSetFromMap(IdentityHashMap<Node.Object, Boolean>())
        private val checkedUnknowns = HashSet<JavaType>()
        private val unwrappedWalked = Collections.newSetFromMap(IdentityHashMap<Node.Object, Boolean>())
        private val checkedHiddenIds = IdentityHashMap<Node.Object, MutableSet<String>>()
        private val wrapped = EnteredValues()

        fun walk(model: WrittenModel, path: String) = walk(model, model.root, path)

        private fun walk(model: WrittenModel, node: Node, path: String, property: Node.Property? = null) {
            when (node) {
                is Node.Bean -> if (walked.add(model to node.ref)) objectAt(model, model.objectOf(node), path)
                is Node.Object -> objectAt(model, node, path)
                is Node.Array -> walk(model, node.element, "$path[]", property)
                is Node.Map -> {
                    walk(model, node.key, "$path{key}", property)
                    walk(model, node.value, "$path{}", property)
                }
                is Node.Reference -> walk(model, node.content, path, property)
                is Node.Union -> unionAt(model, node, path)
                is Node.Unknown -> unknownAt(node, path)
                is Node.Declared -> if (wrapped.enter(node) && WrappedValues.isReadBack(node, property)) {
                    WrappedValues.insideOf(model, node)?.let { walk(model, it, path) }
                }
                is Node.Scalar, is Node.Enum, is Node.Tree -> Unit
            }
        }

        /**
         * Inspects a bean written by Jackson's empty-bean `UnknownSerializer` (`{}`), such as a Java class whose every
         * property is write-only (#9180): the written model holds it as [Node.Unknown], so its reader is consulted
         * directly and any property the class reads that [writer] leaves out is refused.
         */
        private fun unknownAt(node: Node.Unknown, path: String) {
            if (node.serializer != UNKNOWN_SERIALIZER || !checksType(node.type)) return
            if (!checkedUnknowns.add(node.type)) return
            val reading = writer.reader._deserializationContext()
            val deserializer = unknownBeanDeserializer(reading, node.type) ?: return
            val written = if (writer == Writer.COMMAND_BODY) {
                CommandBodyJson.properties(node.type.rawClass).orEmpty()
            } else {
                emptySet()
            }
            val builder = deserializer is BuilderBasedDeserializer
            unknownSettables(deserializer)
                .filter { it.name !in written }
                .filterNot { writer == Writer.SNAPSHOT && isBackReference(reading, it) }
                .forEach { found += "${at(path, it.name)}, ${siteOf(node.type.rawClass, it, builder)}" }
            if (deserializer.hasAnySetter()) {
                found += entriesMessage(deserializer.handledType(), path)
            }
        }

        private fun unknownBeanDeserializer(
            reading: tools.jackson.databind.DeserializationContext,
            type: JavaType,
        ): BeanDeserializerBase? {
            val deserializer = attempt {
                reading.findContextualValueDeserializer(type, null)
            } as? BeanDeserializerBase ?: return null
            val creators = deserializer.valueInstantiator ?: return null
            val readsProps = !creators.canCreateUsingDelegate() &&
                (creators.canCreateFromObjectWith() || creators.canCreateUsingDefault())
            return deserializer.takeIf { readsProps }
        }

        private fun unknownSettables(deserializer: BeanDeserializerBase): Sequence<SettableBeanProperty> =
            (deserializer.properties().asSequence() + deserializer.creatorProperties().asSequence())
                .filterNot { it is ObjectIdValueProperty }
                .distinctBy { it.name }

        private fun isBackReference(
            reading: tools.jackson.databind.DeserializationContext,
            settable: SettableBeanProperty,
        ): Boolean = settable.member?.let { member ->
            attempt { reading.annotationIntrospector.findReferenceType(reading.config, member)?.isBackReference } == true
        } == true

        private fun unionAt(model: WrittenModel, union: Node.Union, path: String) {
            val readAs = union.readAs
            val hiddenId = hiddenTypeId(union.typeId)
            union.branches.forEach { branch ->
                val leaf = branch.node.type.rawClass
                val unnamed = leaf == union.type.rawClass || readAs
                val branchPath = if (unnamed) path else "$path<${leaf.simpleName}>"
                if (hiddenId != null) {
                    model.objectOf(branch.node)?.let { owner ->
                        if (checkedHiddenIds.getOrPut(owner) { HashSet() }.add(hiddenId)) {
                            found += hiddenTypeIdReads(model, owner, hiddenId, branchPath)
                        }
                    }
                }
                walk(model, branch.node, branchPath)
            }
        }

        private fun hiddenTypeId(typeId: Node.TypeId?): String? {
            if (typeId == null || typeId.visible) return null
            if (typeId.inclusion != Node.TypeIdInclusion.EXISTING_PROPERTY &&
                typeId.inclusion != Node.TypeIdInclusion.PROPERTY
            ) {
                return null
            }
            return typeId.property
        }

        /**
         * A property a polymorphic branch reads under the type id's name when `@JsonTypeInfo` does not pass it through
         * (`visible = false`, #9193): Jackson's type deserializer consumes the property before the branch's reader
         * runs, so the class never receives what was written.
         */
        private fun hiddenTypeIdReads(
            model: WrittenModel,
            owner: Node.Object,
            typeIdName: String,
            path: String,
        ): List<String> {
            if (!owner.readsProperties || isPlatform(owner.type.rawClass)) return emptyList()
            val note = "(consumed by @JsonTypeInfo as its type id; set visible = true on @JsonTypeInfo)"
            val direct = owner.properties
                .filter {
                    it.written && it.read != null && it.name == typeIdName &&
                        !isFinalField(owner.type.rawClass, it) && writer.loses(it)
                }
                .map { "${at(path, it.name)}, ${siteOf(owner, it)} $note" }
            val unwrapped = model.writtenOf(owner)
                .filter { it.kind == Node.Placed.Kind.PROPERTY && it.owner !== owner && it.name == typeIdName }
                .mapNotNull { placed ->
                    val inner = placed.owner
                    val property = checkNotNull(placed.property)
                    if (!inner.readsProperties || isPlatform(inner.type.rawClass)) return@mapNotNull null
                    if (property.read == null || isFinalField(inner.type.rawClass, property) || !writer.loses(property)) {
                        return@mapNotNull null
                    }
                    "${at(path, placed.name)}, ${siteOf(inner, property)} $note"
                }
            return (direct + unwrapped).distinct()
        }

        private fun isFinalField(owner: Class<*>, property: Node.Property): Boolean {
            if (property.read != Node.Read.FIELD) return false
            val declaring = property.reading ?: property.declaring ?: owner
            val field = attempt { declaring.getDeclaredField(property.internalName) } ?: return false
            return Modifier.isFinal(field.modifiers)
        }

        private fun objectAt(model: WrittenModel, owner: Node.Object, path: String) {
            val platform = isPlatform(owner.type.rawClass)
            if (checksType(owner.type) && checked.add(owner)) {
                found += unwritten(owner, path)
            }
            placedAt(model, owner, path, platform)
            if (writer == Writer.COMMAND_BODY) {
                bodyOnlyAt(model, owner, path)
            }
        }

        private fun placedAt(model: WrittenModel, owner: Node.Object, path: String, platform: Boolean) {
            model.writtenOf(owner).filter { it.kind == Node.Placed.Kind.PROPERTY }.forEach { placed ->
                val inner = placed.owner
                val property = checkNotNull(placed.property)
                if (inner !== owner && checksType(inner.type) && checked.add(inner)) {
                    found += unwrittenInPlace(inner, path)
                }
                val nextPath = if (platform || property.unwrapped != null) path else at(path, placed.name)
                walk(model, property.node, nextPath, property)
            }
            WrappedValues.readBackEntryOf(model, owner)?.let { walk(model, it, "$path{}") }
            // A member written in its owner's place whose class writes nothing is placed nowhere: what it reads is lost
            // at any unwrapping depth (#9192).
            unwrappedAt(model, owner, path)
        }

        private fun unwrappedAt(
            model: WrittenModel,
            owner: Node.Object,
            path: String,
            transformer: NameTransformer = NameTransformer.NOP,
            unwrapped: Boolean = false,
        ) {
            if (!unwrappedWalked.add(owner)) return
            if (unwrapped && writer == Writer.COMMAND_BODY) {
                bodyOnlyAt(model, owner, path, transformer)
            }
            owner.properties.filter { it.unwrapped != null && it.written }.forEach { property ->
                val inner = model.objectOf(property.node) ?: return@forEach
                val next = property.unwrapped!!.let {
                    NameTransformer.chainedTransformer(
                        transformer,
                        NameTransformer.simpleTransformer(it.prefix, it.suffix),
                    )
                }
                if (checksType(inner.type) && checked.add(inner)) {
                    found += unwrittenInPlace(inner, path)
                }
                unwrappedAt(model, inner, path, next, unwrapped = true)
            }
        }

        private fun bodyOnlyAt(
            model: WrittenModel,
            owner: Node.Object,
            path: String,
            transformer: NameTransformer = NameTransformer.NOP,
        ) {
            val body = writer.written(owner).orEmpty()
            owner.properties.filter { !it.written && it.name in body }
                .forEach { walk(model, it.node, at(path, transformer.transform(it.name))) }
        }

        /**
         * What an unwrapped object [inner], written in its owner's place at [path], reads and [writer] leaves out.
         * Prefixed unwrapped writers carry prefixed names (`p_a`), while unwritten properties and [Writer.COMMAND_BODY]
         * carry unprefixed wire names (`a`), so a written property (`it.written`) or one whose wire name is in the
         * command body is carried.
         */
        private fun unwrittenInPlace(inner: Node.Object, path: String): List<String> {
            if (!inner.readsProperties) return emptyList()
            val body = if (writer == Writer.COMMAND_BODY) {
                writer.written(inner) ?: return emptyList()
            } else {
                emptySet()
            }
            val writtenNames = inner.properties.filter { it.written }.mapTo(HashSet()) { it.name } +
                listOfNotNull(inner.open?.anyGetter)
            val properties = inner.properties
                .filter {
                    it.read != null && it.name !in writtenNames &&
                        (writer != Writer.COMMAND_BODY || it.name !in body) &&
                        (it.unwrapped == null || !it.written)
                }
                .filter(writer::loses)
                .map { "${at(path, it.name)}, ${siteOf(inner, it)}" }
            return properties + listOfNotNull(entriesOf(inner, path))
        }

        private fun unwritten(owner: Node.Object, path: String): List<String> {
            val written = writer.written(owner) ?: return emptyList()
            if (!owner.readsProperties) return emptyList()
            val properties = owner.properties
                .filter { it.read != null && it.name !in written && (it.unwrapped == null || !it.written) }
                .filter(writer::loses)
                .map { "${at(path, it.name)}, ${siteOf(owner, it)}" }
            return properties + listOfNotNull(entriesOf(owner, path))
        }

        private fun entriesOf(owner: Node.Object, path: String): String? {
            if (owner.open?.anyGetter != null) return null
            val anySetter = owner.anySetter ?: return null
            return entriesMessage(anySetter, path)
        }

        private fun entriesMessage(anySetter: Class<*>, path: String): String {
            val reads = "the entries the @JsonAnySetter of ${anySetter.name} reads"
            return if (path.isEmpty()) reads else "$path, $reads"
        }

        private fun siteOf(owner: Node.Object, property: Node.Property): String {
            val reading = (property.reading ?: property.declaring ?: owner.type.rawClass).name
            return siteText(property.read, reading)
        }

        private fun siteOf(owner: Class<*>, settable: SettableBeanProperty, builder: Boolean): String {
            val reading = (settable.member?.declaringClass ?: owner).name
            return siteText(readKindOf(settable, builder), reading)
        }

        private fun siteText(read: Node.Read?, reading: String): String = when (read) {
            Node.Read.BUILDER -> "a property of its builder $reading"
            Node.Read.CREATOR -> "a constructor parameter of $reading"
            Node.Read.SETTER -> "a setter of $reading"
            Node.Read.SETTERLESS -> "a getter-only property of $reading"
            else -> "a field of $reading"
        }
    }

    private const val UNKNOWN_SERIALIZER = "tools.jackson.databind.ser.impl.UnknownSerializer"

    private fun isPlatform(type: Class<*>): Boolean = UNWALKED.any { type.name.startsWith(it) }

    /**
     * Whether [type] is checked for unwritten reads: any non-platform class, or a platform generic wrapper (such as
     * `kotlin.Pair` or `kotlin.Triple`) whose type arguments reach a non-platform class (#9404).
     */
    private fun checksType(type: JavaType): Boolean = when {
        type.isPrimitive -> false
        type.isArrayType -> checksType(type.contentType)
        !isPlatform(type.rawClass) -> true
        else -> type.bindings.typeParameters.any(::checksType)
    }

    private fun at(path: String, name: String): String = if (path.isEmpty()) name else "$path.$name"

    private val UNWALKED = WrittenShapes.UNWALKED_PACKAGES
}
