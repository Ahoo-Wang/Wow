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
import me.ahoo.wow.spi.json.StateJson
import me.ahoo.wow.spi.json.WowJson
import tools.jackson.databind.json.JsonMapper
import me.ahoo.wow.manifest.tools.WrittenNode as Node

/**
 * The build's check that a payload's class reads only what its writer writes (#7684, #7702): a value the class reads,
 * which its writer leaves out, is lost wherever the payload is written and read again, silently when it may be null,
 * and a required one fails to read there. The rule is one, its writer passed in ([Writer]):
 *
 * - a command's body, which Wow writes again from its object on every hop it makes (a forward, the command topic, a
 *   peer's relay, a saga's or a timer's command, a schedule), by [CommandBodyJson], which writes what the class reads,
 *   a write-only property included;
 * - an event, which the log holds as Wow's JSON writes it ([StateJson]), and a write-only value is in none of it.
 *
 * So a write-only property travels on a command and is refused on an event, by the same rule. What the class reads
 * and what Wow's JSON writes of it is the model of the payload ([WrittenModel], one walk of each in a run through
 * [WrittenModels]): a constructor parameter, a setter or a field its reader sets, a builder's property, and the entries
 * of a `@JsonAnySetter`. What the body a node writes holds, its writer says ([CommandBodyJson.properties]). Every value
 * the payload's JSON holds is held to the same rule: a property's, an unwrapped value's properties in its owner's
 * place, a container's elements and values, a reference's content, a polymorphic value's branches.
 *
 * What neither can say passes, named here: a class a writer cannot say the properties of (a serializer of its own,
 * `@JsonValue`, a value class, an `@JsonAnyGetter`'s entries beside its properties), and one read otherwise than
 * property by property (a deserializer or a converter of its own, a delegating creator), which the writer writes whole
 * and cannot see into. A state is not held here: a snapshot that does not read back as written is replayed instead.
 *
 * Where the model finds more than this check refused before it read the model, that earlier answer is kept until the
 * schema check refuses what the model cannot describe, each place named and held once in the walk ([KeptAtMain]).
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
                "JSON writes (a val, not write-only), or @JsonIgnore it with a default its class gives",
        ) {
            override fun written(owner: Node.Object): Set<String>? {
                if (owner.open?.anyGetter != null) return null
                return owner.properties.filter { it.written }.mapTo(HashSet()) { it.name } + owner.open?.appended.orEmpty()
            }
        },
        ;

        /**
         * The names this writer writes of [owner]: of its class, for the body a node writes; of the object, for Wow's
         * JSON. Null when it cannot say them (an any-getter's entries beside them).
         */
        abstract fun written(owner: Node.Object): Set<String>?
    }

    /**
     * Where this check keeps the answer it gave before it read the model (on `main`, hence the name) over the model's,
     * until the schema check refuses what the model cannot describe: each named, and held in one place of the walk.
     * Deleting one, and its one guard, turns the model's answer on there, and only its rows of
     * `UnwrittenReadsModelTest`'s table change.
     */
    enum class KeptAtMain {
        /**
         * An event's object is held to what Wow's JSON writes of its class, as before, not of its position: a
         * property's own `@JsonIgnoreProperties` drops a value at its position that the class writes.
         */
        CLASS_WRITES,

        /**
         * The walk goes below a property only where Wow's JSON writes it, as it did before: not below a write-only
         * property of a command, whose body a node writes.
         */
        BODY_ONLY_VALUES,

        /**
         * An unwrapped value's object is walked for its values only, as before, not held itself to what its owner's
         * place writes of it.
         */
        UNWRAPPED_OBJECTS,

        /**
         * Below a node the model cannot describe ([WrittenNode.Unknown]), each of its type's arguments is walked, as
         * this check walked them before; the schema check is to refuse the node itself.
         */
        UNKNOWN_ARGUMENTS,
    }

    /** A value [writer] leaves out, at its payload's [label]: the path to it and what reads it. */
    data class Problem(val writer: Writer, val label: String, val what: String) {
        override fun toString(): String = "$label: $what"
    }

    /**
     * Where the commands and the events of [fragment], of the classes [types] holds by schema key, read a value their
     * writer leaves out, by the models of this run ([models]).
     */
    fun problems(fragment: Manifest, types: Map<String, Class<*>>, models: WrittenModels): List<Problem> = buildList {
        fun check(owner: String, kind: String, name: String, schema: String, writer: Writer) {
            val type = types[Manifest.schemaKey(schema)] ?: return
            addAll(problems("$owner $kind $name (${type.name})", type, writer, models))
        }
        fragment.contexts.forEach { context ->
            context.commands.forEach { check(context.name, "command", it.name, it.schema, Writer.COMMAND_BODY) }
            context.aggregates.forEach { aggregate ->
                val owner = "${context.name}.${aggregate.name}"
                aggregate.commands.forEach { check(owner, "command", it.name, it.schema, Writer.COMMAND_BODY) }
                aggregate.events.forEach { check(owner, "event", it.name, it.schema, Writer.WOW_JSON) }
            }
        }
    }

    /**
     * Where [root], a payload [writer] writes, labelled [label], and each value it holds read a value [writer] leaves
     * out: each class once, at the first path that reaches it.
     */
    fun problems(
        label: String,
        root: Class<*>,
        writer: Writer,
        models: WrittenModels,
        kept: Set<KeptAtMain> = KeptAtMain.entries.toSet(),
    ): List<Problem> = Walk(writer, models, kept).also { it.walk(models.of(root, StateJson.mapper, writer.reader), "") }
        .found.map { Problem(writer, label, it) }

    /** The failure of [problems]: for each writer, its payloads and why, then what to do. */
    fun problem(problems: List<Problem>): String =
        problems.groupBy { it.writer }.entries.joinToString(" ") { (writer, found) ->
            "${writer.payloads} whose classes read a value ${writer.writerName} leaves out: " +
                "${found.joinToString("; ")}. ${writer.consequence}; an @JsonAnySetter needs an @JsonAnyGetter that " +
                "gives its entries."
        }

    /**
     * One payload's walk of its model, each class held once, at the first path that reaches it, the earlier answer
     * kept where [kept] says.
     */
    private class Walk(
        private val writer: Writer,
        private val models: WrittenModels,
        private val kept: Set<KeptAtMain>
    ) {
        val found = mutableListOf<String>()
        private val checked = HashSet<Class<*>>()
        private val walked = HashSet<Pair<WrittenModel, Int>>()
        private val unwrapped = java.util.Collections.newSetFromMap(java.util.IdentityHashMap<Node.Object, Boolean>())

        fun walk(model: WrittenModel, path: String) = walk(model, model.root, path)

        private fun walk(model: WrittenModel, node: Node, path: String) {
            when (node) {
                is Node.Bean -> if (walked.add(model to node.ref)) objectAt(model, model.objectOf(node), path)
                is Node.Object -> objectAt(model, node, path)
                is Node.Array -> walk(model, node.element, "$path[]")
                is Node.Map -> walk(model, node.value, "$path{}")
                is Node.Reference -> walk(model, node.content, path)
                is Node.Union -> unionAt(model, node, path)
                is Node.Unknown -> if (KeptAtMain.UNKNOWN_ARGUMENTS in kept) {
                    node.type.bindings.typeParameters.forEach { argument ->
                        walk(models.of(argument.rawClass, StateJson.mapper, writer.reader), path)
                    }
                }
                is Node.Scalar, is Node.Enum, is Node.Tree, is Node.Declared -> Unit
            }
        }

        /**
         * A union's branches, each under its class's simple name; a branch of the union's own class at the union's
         * path, as this check named it before, and so the one class an abstract type is read as, which no type id names.
         */
        private fun unionAt(model: WrittenModel, union: Node.Union, path: String) = union.branches.forEach { branch ->
            val leaf = branch.node.type.rawClass
            val unnamed = leaf == union.type.rawClass || (union.typeId == null && union.branches.size == 1)
            walk(model, branch.node, if (unnamed) path else "$path<${leaf.simpleName}>")
        }

        private fun objectAt(model: WrittenModel, owner: Node.Object, path: String) {
            val platform = UNWALKED.any { owner.type.rawClass.name.startsWith(it) }
            if (!platform && checked.add(owner.type.rawClass)) found += unwritten(owner, path)
            model.writtenOf(owner).filter { it.kind == Node.Placed.Kind.PROPERTY }.forEach { placed ->
                val inner = placed.owner
                if (KeptAtMain.UNWRAPPED_OBJECTS !in kept && inner !== owner && unwrapped.add(inner)) {
                    found += unwrittenInPlace(inner, path)
                }
                walk(model, checkNotNull(placed.property).node, if (platform) path else at(path, placed.name))
            }
            if (KeptAtMain.BODY_ONLY_VALUES !in kept && writer == Writer.COMMAND_BODY) {
                val body = writer.written(owner).orEmpty()
                owner.properties.filter { !it.written && it.name in body }
                    .forEach { walk(model, it.node, at(path, it.name)) }
            }
        }

        /** What an unwrapped value's object, written in its owner's place at [path], reads and that place leaves out. */
        private fun unwrittenInPlace(inner: Node.Object, path: String): List<String> {
            val written = inner.properties.filter { it.written }.map { it.name }.toSet()
            return inner.properties.filter { it.read != null && it.name !in written && it.unwrapped == null }
                .map { "${at(path, it.name)}, ${siteOf(it)}" }
        }

        /** What [owner], at [path], reads and the writer leaves out: each property, and its any-setter's entries. */
        private fun unwritten(owner: Node.Object, path: String): List<String> {
            // A writer that cannot say the object's properties writes it as it says, and one read whole is read so.
            val judged = if (KeptAtMain.CLASS_WRITES in kept) classObjectOf(owner) else owner
            val written = writer.written(judged) ?: return emptyList()
            if (!owner.readsProperties) return emptyList()
            // An unwrapped value's properties are written in place, and its value is walked as any value's.
            val properties = owner.properties
                .filter { it.read != null && it.name !in written && it.unwrapped == null }
                .map { "${at(path, it.name)}, ${siteOf(it)}" }
            val entries = if (owner.anySetter) {
                val reads = "the entries the @JsonAnySetter of ${owner.type.rawClass.name} reads"
                if (path.isEmpty()) reads else "$path, $reads"
            } else {
                null
            }
            return properties + listOfNotNull(entries)
        }

        /** [owner]'s class's own object, as Wow's JSON writes the class where nothing holds it. */
        private fun classObjectOf(owner: Node.Object): Node.Object {
            val type = owner.type.rawClass
            return models.of(type, StateJson.mapper, writer.reader).objects.firstOrNull { it.type.rawClass == type }
                ?: owner
        }

        /** Where [property] is read: a constructor's parameter, a setter, a field, or a builder's property. */
        private fun siteOf(property: Node.Property): String {
            val declaring = property.declaring?.name
            return when (property.read) {
                Node.Read.BUILDER -> "a property of its builder $declaring"
                Node.Read.CREATOR -> "a constructor parameter of $declaring"
                Node.Read.SETTER -> "a setter of $declaring"
                else -> "a field of $declaring"
            }
        }
    }

    /** [name] below [path], the root's own when [path] is empty. */
    private fun at(path: String, name: String): String = if (path.isEmpty()) name else "$path.$name"

    private val UNWALKED = WrittenShapes.UNWALKED_PACKAGES
}
