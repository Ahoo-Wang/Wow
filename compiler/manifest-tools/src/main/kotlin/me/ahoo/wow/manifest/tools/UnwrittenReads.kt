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

import com.fasterxml.jackson.annotation.JsonSubTypes
import me.ahoo.wow.manifest.Manifest
import me.ahoo.wow.spi.json.CommandBodyJson
import me.ahoo.wow.spi.json.StateJson
import me.ahoo.wow.spi.json.WowJson
import tools.jackson.databind.BeanProperty
import tools.jackson.databind.JavaType
import tools.jackson.databind.json.JsonMapper
import tools.jackson.databind.jsonFormatVisitors.JsonFormatVisitorWrapper
import tools.jackson.databind.jsonFormatVisitors.JsonObjectFormatVisitor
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
 * `@JsonValue`, a value class, an `@JsonAnyGetter`'s entries beside its properties), nor, but where the earlier answer
 * is kept ([KeptAtMain.DECLARED_VALUES]), anything below it; one read
 * otherwise than property by property (a deserializer or a converter of its own, a delegating creator), which the
 * writer writes whole and cannot see into. One whose reader Jackson refuses to build reads nothing in the model either,
 * and passes until the schema check tells it apart from one read whole and refuses it: Jackson fails every read of it.
 * A state is not held here: a snapshot that does not read back as written is replayed instead.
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
            override fun written(owner: Node.Object): Set<String>? = declared(owner.type.rawClass)

            override fun declared(type: Class<*>): Set<String>? = CommandBodyJson.properties(type)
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

            override fun declared(type: Class<*>): Set<String>? = CommandBodyJson.properties(type, StateJson.mapper)
        },
        ;

        /**
         * The names this writer writes of [owner]: of its class, for the body a node writes; of the object, for Wow's
         * JSON. Null when it cannot say them (an any-getter's entries beside them).
         */
        abstract fun written(owner: Node.Object): Set<String>?

        /**
         * The names this writer writes of [type] as its own serializer says, as this check judged a declared type before
         * it read the model ([KeptAtMain.OWN_DECLARATIONS]). Null when it cannot say them.
         */
        abstract fun declared(type: Class<*>): Set<String>?
    }

    /**
     * Where this check keeps the answer it gave before it read the model (on `main`, hence the name) over the model's,
     * until the schema check refuses what the model cannot describe: each named, and held in one place of the walk.
     * Deleting one, and its one guard, turns the model's answer on there, and only its rows of
     * `UnwrittenReadsModelTest`'s table change.
     */
    enum class KeptAtMain {
        /**
         * An object is held to, and walked below, what Wow's JSON writes of its class where nothing holds it, as before,
         * not of its position: a property's own `@JsonIgnoreProperties` or `@JsonSerialize(as = …)` drops at its
         * position a value the class writes.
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
         * Below a platform type the model cannot describe ([WrittenNode.Unknown], an `Iterable`), each of its type's
         * arguments is walked, as this check walked them before; the schema check is to refuse the node itself.
         */
        UNKNOWN_ARGUMENTS,

        /**
         * An object is held to only what its declared type declares, as before: what Jackson's description of the
         * declared type itself reads ([JacksonReads.reading]: its creator's parameters, setters and fields, its
         * builder's properties when a builder builds it less those its own ignorals name, by the name each is read
         * under, its own `@JsonAnySetter`), and, where its reader reads another class, whether the declared type itself
         * is read whole; not what the class it is read as reads (the one class an abstract type is read `as`, a
         * concrete class's own `as`, an abstract type written as itself and read `as` another class), by its own
         * members, its builder or its any-setter. Below the class an abstract type is read as, what the writer writes is
         * what it writes of the abstract type as well, and the walk goes below what Wow's JSON writes of the abstract
         * type, each value of its type and the subtypes its property lists itself, an unwrapped value's properties in
         * its place, whatever the class read as holds. The model's object holds the reader of the class read as; the
         * declared type's own reading and writing are asked of Jackson.
         */
        OWN_DECLARATIONS,

        /**
         * A union's branches are walked only where this check found subtypes before: those the property lists itself
         * ([WrittenNode.Union.listed]), and, of its type and of each listed one, a sealed type's and those its own
         * `@JsonSubTypes` lists ([PolymorphicTypes.subtypesOf]); not those a type inherits from a supertype's listing.
         */
        OWN_SUBTYPES,

        /**
         * Below a value written as another object, or otherwise than its class is where nothing holds it
         * ([WrittenNode.Declared], or a scalar of a class that is none), which the model describes nothing below, the
         * walk goes as it went before: where its class writes it so (its `@JsonValue`, its class's converter), below
         * what that object writes, as its serializer hands the visit on, each value as a declared type's; where its
         * position does (a getter's converter or serializer of its own, a getter's content converter, a map's key),
         * below its class where nothing holds it, as a property's declared type.
         */
        DECLARED_VALUES,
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

        // A class is checked once per declared type's class it is held to, and a bean walked once per declared type,
        // its arguments bound: the class an abstract type is read as, checked in that type's terms, is checked again
        // where a payload holds it itself, and walked below each type it is read as the class of, as `Box<Knock>` and
        // `Box<Plain>` read as one class write a `Knock` and a `Plain`.
        private val checked = HashSet<Pair<Class<*>, Class<*>?>>()
        private val walked = HashSet<Triple<WrittenModel, Int, JavaType?>>()
        private val declaredWrites = HashMap<JavaType, Map<String, BeanProperty>>()

        // The declared types whose values the walk is in ([objectAt], [modelAt]), outermost first: it goes into none of
        // them again, nor, but where its member declares it over no type variable, a deeper one of its class
        // ([DeeperTypes]), which a class whose arguments grow at each level writes, since the last such fixed type
        // ([sinceFixed], its index).
        private val declaredTypes = ArrayList<JavaType>()
        private var sinceFixed = 0
        private val writing = StateJson.mapper._serializationContext()
        private val reading = writer.reader._deserializationContext()
        private val lookups = WrittenLookups(StateJson.mapper, writer.reader, writing, reading)
        private val ownReads = OwnReads(writer, lookups)
        private val unwrapped = java.util.Collections.newSetFromMap(java.util.IdentityHashMap<Node.Object, Boolean>())

        fun walk(model: WrittenModel, path: String) = walk(model, model.root, path)

        private fun walk(model: WrittenModel, node: Node, path: String, declared: JavaType? = null) {
            when (node) {
                is Node.Bean -> if (walked.add(Triple(model, node.ref, declared))) {
                    objectAt(model, model.objectOf(node), path, declared)
                }
                is Node.Object -> objectAt(model, node, path, declared)
                is Node.Array -> walk(model, node.element, "$path[]")
                is Node.Map -> {
                    walk(model, node.key, "$path{key}")
                    walk(model, node.value, "$path{}")
                }
                is Node.Reference -> walk(model, node.content, path)
                is Node.Union -> unionAt(model, node, path)
                is Node.Unknown -> if (KeptAtMain.UNKNOWN_ARGUMENTS in kept) unknownAt(node, path)
                is Node.Declared, is Node.Scalar -> if (KeptAtMain.DECLARED_VALUES in kept) declaredValueAt(node, path)
                is Node.Enum, is Node.Tree -> Unit
            }
        }

        private fun unknownAt(node: Node.Unknown, path: String) {
            if (!isPlatform(node.type.rawClass)) return
            node.type.bindings.typeParameters.forEach { argument ->
                walk(models.of(argument, StateJson.mapper, writer.reader), path)
            }
        }

        /**
         * A value [node] at [path], written otherwise than its class is where nothing holds it, or as another object:
         * where its position writes it so (a getter's converter or serializer of its own, a content converter, a map's
         * key), its class where nothing holds it ([modelAt]); where its class does (its `@JsonValue`, its class's
         * converter), below what that object writes, as its serializer hands the visit on ([declaredWritesOf]), each
         * value as a declared type's, the type held from here ([declaredTypes]).
         */
        private fun declaredValueAt(node: Node, path: String) {
            val own = models.of(node.type, StateJson.mapper, writer.reader).root
            when {
                own != node -> modelAt(node.type, path, fixed = false)
                node is Node.Declared -> holding(node.type) {
                    declaredWritesOf(node.type).forEach { (name, value) -> declaredAt(value, at(path, name)) }
                }
            }
        }

        /**
         * A union's branches, each under its class's simple name; a branch of the union's own class at the union's
         * path, as this check named it before, and so the one class an abstract type is read as, which no type id names.
         */
        private fun unionAt(model: WrittenModel, union: Node.Union, path: String) {
            val readAs = union.readAs
            val own = if (KeptAtMain.OWN_SUBTYPES in kept) {
                (listOf(union.type.rawClass) + union.listed).flatMapTo(HashSet()) { ownLeavesOf(it) } + union.listed
            } else {
                null
            }
            union.branches.forEach { branch ->
                val leaf = branch.node.type.rawClass
                val unnamed = leaf == union.type.rawClass || readAs
                if (own == null || unnamed || leaf in own) {
                    walk(model, branch.node, if (unnamed) path else "$path<${leaf.simpleName}>", heldTo(union, leaf))
                }
            }
        }

        /** The declared type [union]'s branch of [leaf] is held to: the abstract type, of the one class it is read as. */
        private fun heldTo(union: Node.Union, leaf: Class<*>): JavaType? =
            union.type.takeIf { union.readAs && leaf != union.type.rawClass }

        /** The subtypes this check found of [type] before, at any depth: a sealed type's, and its own listed ones. */
        private fun ownLeavesOf(type: Class<*>, seen: MutableSet<Class<*>> = HashSet()): Set<Class<*>> {
            if (!seen.add(type)) return emptySet()
            return PolymorphicTypes.subtypesOf(type).flatMapTo(HashSet()) { ownLeavesOf(it, seen) + it }
        }

        private fun objectAt(model: WrittenModel, owner: Node.Object, path: String, declared: JavaType?) {
            val (below, written) = checkAt(model, owner, path, declared)
            // Below the class an abstract type is read as, what the type writes, where [KeptAtMain.OWN_DECLARATIONS]
            // keeps to it.
            val type = declared?.takeIf { KeptAtMain.OWN_DECLARATIONS in kept }
            placedAt(below, written, path, isPlatform(owner.type.rawClass), type == null)
            // The type held from its first entry, a union's as a model's root's: a value of it below is walked no more.
            type?.let { held ->
                holding(held) { declaredWritesOf(held).forEach { (name, value) -> declaredAt(value, at(path, name)) } }
            }
            if (KeptAtMain.BODY_ONLY_VALUES !in kept && writer == Writer.COMMAND_BODY) {
                bodyOnlyAt(model, owner, declared, path)
            }
        }

        /**
         * [owner] at [path] checked once for each class and declared type's class it is held to ([declared]), against
         * what is written of it, which is walked below it: of its class, where it stands alone, or of its position.
         */
        private fun checkAt(
            model: WrittenModel,
            owner: Node.Object,
            path: String,
            declared: JavaType?
        ): Pair<WrittenModel, Node.Object> {
            val (below, written) = if (KeptAtMain.CLASS_WRITES in kept) classModelOf(model, owner) else model to owner
            if (!isPlatform(owner.type.rawClass) && checked.add(owner.type.rawClass to declared?.rawClass)) {
                found += unwritten(owner, written, path, declared?.rawClass)
            }
            return below to written
        }

        /**
         * The values of the properties [below] writes of [written], at [path] (in its place where it is a [platform]
         * class's), each unwrapped value's object judged in its place; the values only where [ownValues] (not below the
         * class an abstract type is read as, where what the type writes is walked instead, an unwrapped value's
         * properties in their place included).
         */
        private fun placedAt(
            below: WrittenModel,
            written: Node.Object,
            path: String,
            platform: Boolean,
            ownValues: Boolean
        ) {
            below.writtenOf(written).filter { it.kind == Node.Placed.Kind.PROPERTY }.forEach { placed ->
                val inner = placed.owner
                val property = checkNotNull(placed.property)
                if (KeptAtMain.UNWRAPPED_OBJECTS !in kept && inner !== written && unwrapped.add(inner)) {
                    found += unwrittenInPlace(inner, path)
                }
                if (ownValues) walk(below, property.node, if (platform) path else at(path, placed.name))
            }
        }

        /**
         * The value the declared type writes by [property], at [path], below the class the type is read as, walked as
         * this check walked what the declared type writes before, whatever that class holds under its name: the
         * subtypes the property lists itself (`@JsonSubTypes`), then its type, each in its own model, its type's own
         * object checked before the subtypes.
         */
        private fun declaredAt(property: BeanProperty, path: String) {
            val listed = property.getAnnotation(JsonSubTypes::class.java)?.value.orEmpty()
            if (listed.isNotEmpty()) {
                val model = models.of(property.type, StateJson.mapper, writer.reader)
                ownAt(model, model.root, path)
            }
            val fixed = DeeperTypes.isFixed(property.member)
            listed.forEach { listedAt(property.type, it.value.java, path, fixed) }
            modelAt(property.type, path, fixed)
        }

        /**
         * The object a value of [node] is at [path], or of each element or value where [node] holds them as [listedAt]
         * walks them, checked as [objectAt] checks it and walked no further: a union's branches at its own path.
         */
        private fun ownAt(model: WrittenModel, node: Node, path: String) {
            when (node) {
                is Node.Bean, is Node.Object -> checkAt(model, checkNotNull(model.objectOf(node)), path, null)
                is Node.Array -> ownAt(model, node.element, "$path[]")
                is Node.Map -> ownAt(model, node.value, "$path{}")
                is Node.Union -> node.branches.forEach { branch ->
                    val leaf = branch.node.type.rawClass
                    val owner = model.objectOf(branch.node)?.takeIf { leaf == node.type.rawClass || node.readAs }
                    owner?.let { checkAt(model, it, path, heldTo(node, leaf)) }
                }
                else -> Unit
            }
        }

        /**
         * [listed], a subtype a declared type's property lists itself, at [path]: of its value, elements or values, of
         * a type [fixed] as the property's ([modelAt]).
         */
        private fun listedAt(type: JavaType, listed: Class<*>, path: String, fixed: Boolean) {
            when {
                type.isArrayType || type.isCollectionLikeType -> listedAt(type.contentType, listed, "$path[]", fixed)
                type.isMapLikeType -> listedAt(type.contentType, listed, "$path{}", fixed)
                else -> attempt { writing.typeFactory.constructSpecializedType(type, listed) }
                    ?.let { modelAt(it, "$path<${listed.simpleName}>", fixed) }
            }
        }

        /**
         * [type]'s own model, walked at [path] once on the way down ([declaredTypes]): where it is not in it already,
         * and, but where its member declares it over no type variable ([fixed]), as `main` went into each type once,
         * not in a deeper one of its class ([DeeperTypes]) the walk went into since the last such fixed type, which
         * holds no argument of a type above it.
         */
        private fun modelAt(type: JavaType, path: String, fixed: Boolean) {
            val held = if (fixed) {
                declaredTypes.any { it == type }
            } else {
                declaredTypes.subList(sinceFixed, declaredTypes.size).any { DeeperTypes.isAtLeast(type, it) }
            }
            if (!held) {
                val outer = sinceFixed
                if (fixed) sinceFixed = declaredTypes.size
                holding(type) { walk(models.of(type, StateJson.mapper, writer.reader), path) }
                sinceFixed = outer
            }
        }

        /** [block] walked with [type] held among the declared types the walk is in ([declaredTypes]). */
        private inline fun holding(type: JavaType, block: () -> Unit) {
            declaredTypes += type
            block()
            declaredTypes.removeAt(declaredTypes.lastIndex)
        }

        /**
         * What Wow's JSON writes of [type] by its own serializer, each name's writer, as its writers told this check
         * before, which walked it below a value read as another class: an unwrapped value's properties in its place,
         * under the names written there, and no any-getter's entries; where it is written as another object, by its
         * `@JsonValue` or its class's converter, that object's, as its serializer hands the visit on. None where it
         * writes no properties, or Jackson refuses to build its serializer or what it unwraps.
         */
        private fun declaredWritesOf(type: JavaType): Map<String, BeanProperty> = declaredWrites.getOrPut(type) {
            val serializer = lookups.plainOf(type) ?: return@getOrPut emptyMap()
            val written = LinkedHashMap<String, BeanProperty>()
            val properties = object : JsonObjectFormatVisitor.Base(writing) {
                override fun property(prop: BeanProperty) {
                    written[prop.name] = prop
                }

                override fun optionalProperty(prop: BeanProperty) {
                    written[prop.name] = prop
                }
            }
            val visitor = object : JsonFormatVisitorWrapper.Base(writing) {
                override fun expectObjectFormat(type: JavaType): JsonObjectFormatVisitor = properties
            }
            lookups.built { serializer.acceptJsonFormatVisitor(visitor, type) }?.let { written }.orEmpty()
        }

        /**
         * The values of [owner]'s properties only a command's body writes (write-only ones), walked as any value; below
         * the class an abstract type is read as, those the type's body writes, where [KeptAtMain.OWN_DECLARATIONS] keeps
         * to it.
         */
        private fun bodyOnlyAt(model: WrittenModel, owner: Node.Object, declared: JavaType?, path: String) {
            val body = writer.written(owner).orEmpty()
            val declaredBody = declared?.takeIf { KeptAtMain.OWN_DECLARATIONS in kept }
                ?.let { ownReads.of(it.rawClass).written.orEmpty() }
            owner.properties.filter { !it.written && it.name in body && declaredBody?.contains(it.name) != false }
                .forEach { walk(model, it.node, at(path, it.name)) }
        }

        /** What an unwrapped value's object, written in its owner's place at [path], reads and that place leaves out. */
        private fun unwrittenInPlace(inner: Node.Object, path: String): List<String> {
            // What Wow's JSON writes there: the model holds no names in place for a write-only value the body writes.
            val written = inner.properties.filter { it.written }.map { it.name }.toSet()
            return inner.properties.filter { it.read != null && it.name !in written && it.unwrapped == null }
                .map { "${at(path, it.name)}, ${siteOf(inner, it)}" }
        }

        /**
         * What [owner], at [path], reads and the writer leaves out of [judged] (its class's object, or itself): each
         * property, and its any-setter's entries. Where [KeptAtMain.OWN_DECLARATIONS] keeps to its declared type (the
         * abstract type it is read as the class of, [declared], else its own), of what the type's own declaration holds,
         * its any-setter's entries and a property no member reads named as the type itself reads it, and, where the
         * class read as is another, as the type itself is read, and below the class an abstract type is read as, with
         * what the type's writer writes.
         */
        private fun unwritten(
            owner: Node.Object,
            judged: Node.Object,
            path: String,
            declared: Class<*>?
        ): List<String> {
            val type = declared ?: owner.type.rawClass
            val own = if (KeptAtMain.OWN_DECLARATIONS in kept) ownReads.of(type) else null
            // A writer that cannot say the object's properties writes it as it says, and one read whole is read so.
            val written = if (own != null && declared != null) {
                own.written?.let { it + writer.written(judged).orEmpty() }
            } else {
                writer.written(judged)
            } ?: return emptyList()
            if (!readsProperties(owner, own, declared)) return emptyList()
            // An unwrapped value's properties are written in place, and its value is walked as any value's. One no member
            // reads is named as the declared type itself reads it where it keeps to it, as before, else by the type.
            val named = if (own != null) type else owner.type.rawClass
            val properties = owner.properties
                .filter { it.read != null && it.name !in written && it.unwrapped == null }
                .filter { own == null || ownReads.reads(own, it) }
                .map {
                    val ownSite = own?.takeIf { _ -> it.reading == null && it.declaring == null }?.siteOf(it.name)
                    "${at(path, it.name)}, ${ownSite ?: siteOf(owner, it, named)}"
                }
            return properties + listOfNotNull(entriesOf(owner, own, type, path))
        }

        /**
         * Whether [owner] is read property by property: as its declared type is ([own], where it keeps to it) where it
         * is read as another class ([declared], or the type's own `as` or mapping), else as its reader reads it.
         */
        private fun readsProperties(owner: Node.Object, own: OwnRead?, declared: Class<*>?): Boolean =
            if (own != null && (declared != null || own.readAs)) !own.readWhole else owner.readsProperties

        /**
         * The entries [owner]'s any-setter reads at [path], where the declared type [type]'s own description ([own])
         * keeps it.
         */
        private fun entriesOf(owner: Node.Object, own: OwnRead?, type: Class<*>, path: String): String? {
            val anySetter = owner.anySetter
            if (anySetter == null || own?.anySetter == false) return null
            // Named by the declared type where it keeps to it, as before: not the class read as, nor a builder.
            val named = if (own != null) type else anySetter
            val reads = "the entries the @JsonAnySetter of ${named.name} reads"
            return if (path.isEmpty()) reads else "$path, $reads"
        }

        /**
         * [owner]'s type's own object and its model, as Wow's JSON writes the type where nothing holds it, its
         * arguments bound (the root's, or a branch's where the type is a union); [owner] in [model] where the type has
         * none (an abstract type written as itself).
         */
        private fun classModelOf(model: WrittenModel, owner: Node.Object): Pair<WrittenModel, Node.Object> {
            val own = models.of(owner.type, StateJson.mapper, writer.reader)
            return own.objects.firstOrNull { it.type == owner.type }?.let { own to it } ?: (model to owner)
        }

        /**
         * Where [owner]'s [property] is read: a constructor's parameter, a setter, a field, or a builder's property, of
         * the class that declares the member reading it, or of [named] where no member does (a creator property of the
         * class's own value instantiator): [owner]'s class, whose reader reads it, or the declared type it is held to.
         */
        private fun siteOf(owner: Node.Object, property: Node.Property, named: Class<*> = owner.type.rawClass): String {
            val reading = (property.reading ?: property.declaring ?: named).name
            return when (property.read) {
                Node.Read.BUILDER -> "a property of its builder $reading"
                Node.Read.CREATOR -> "a constructor parameter of $reading"
                Node.Read.SETTER -> "a setter of $reading"
                else -> "a field of $reading"
            }
        }
    }

    /** Whether [type] is a platform class, whose object this check walks at its holder's path and does not hold. */
    private fun isPlatform(type: Class<*>): Boolean = UNWALKED.any { type.name.startsWith(it) }

    /** [name] below [path], the root's own when [path] is empty. */
    private fun at(path: String, name: String): String = if (path.isEmpty()) name else "$path.$name"

    private val UNWALKED = WrittenShapes.UNWALKED_PACKAGES
}
