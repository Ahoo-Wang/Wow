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
import tools.jackson.databind.BeanDescription
import tools.jackson.databind.DeserializationConfig
import tools.jackson.databind.ValueDeserializer
import tools.jackson.databind.annotation.JsonDeserialize
import tools.jackson.databind.introspect.BeanPropertyDefinition
import tools.jackson.databind.json.JsonMapper
import tools.jackson.databind.util.Converter

/**
 * A frozen copy of `main`'s [UnwrittenReads] (at `6f549feb09`, before it moved onto the model), renamed and otherwise
 * as it was: the oracle of design step 3, which [UnwrittenReadsMainDifferentialTest] runs beside the check over every
 * fixture. It still reads [JacksonReads] and [WrittenTypes], and is deleted with [JacksonReads] and
 * [UnwrittenReads.KeptAtMain.OWN_DECLARATIONS] at step 4. Its own words follow.
 *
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
 * is Jackson's own description of it, by the reader of its payload: a constructor parameter, a setter or a field
 * Jackson leaves it ([JacksonReads.reads], a `val`'s private field included), a builder's property
 * (`@JsonDeserialize(builder = …)`), and the entries of a `@JsonAnySetter`; what its writer
 * writes, the writer itself says ([CommandBodyJson.properties]). Every value type the payload reaches is held to the
 * same rule, as the walk of what is written meets it ([WrittenTypes]): a property's, a container's elements and
 * values, a polymorphic type's subtypes.
 *
 * What neither can say passes, named here: a class a writer cannot say the properties of (a serializer of its own,
 * `@JsonValue`, a value class, an `@JsonAnyGetter`'s entries beside its properties), and one read otherwise than
 * property by property (a deserializer or a converter of its own, a delegating creator), which the writer writes whole
 * and cannot see into. A state is not held here: a snapshot that does not read back as written is replayed instead.
 */
internal object MainUnwrittenReads {
    /**
     * A payload's writer: the [payloads] it writes, its [name], the [mapper] that reads them back, what it writes of a
     * class ([written]), and why a value it leaves out is lost, with the ways out ([consequence]).
     */
    enum class Writer(
        val payloads: String,
        val writerName: String,
        val mapper: JsonMapper,
        private val written: (Class<*>) -> Set<String>?,
        val consequence: String,
    ) {
        COMMAND_BODY(
            "Commands",
            "the body a node writes",
            WowJson.mapper,
            { CommandBodyJson.properties(it) },
            "Wow writes a command again from its object on every hop it makes (a forward, the command topic, a " +
                "peer's relay, a saga's or a timer's command, a schedule), so such a value is lost there: one that " +
                "may be null reads as null, and a required one fails to read. Keep the value in a property the " +
                "class writes (a val, write-only if it is a secret), or @JsonIgnore it with a default its class " +
                "gives if it is no part of the command",
        ),
        WOW_JSON(
            "Events",
            "Wow's JSON",
            StateJson.mapper,
            { CommandBodyJson.properties(it, StateJson.mapper) },
            "The log holds what Wow's JSON writes of an event, and a write-only value is in none of it, so such a " +
                "value is lost at the append: one that may be null reads back as null, and a required one stops the " +
                "aggregate from loading and its consumers from reading the event. Keep the value in a property Wow's " +
                "JSON writes (a val, not write-only), or @JsonIgnore it with a default its class gives",
        ),
        ;

        /** The names of the properties this writer writes of [type]; null when it cannot say them from the class. */
        fun written(type: Class<*>): Set<String>? = written.invoke(type)
    }

    /** A value [writer] leaves out, at its payload's [label]: the path to it and what reads it. */
    data class Problem(val writer: Writer, val label: String, val what: String) {
        override fun toString(): String = "$label: $what"
    }

    /**
     * Where the commands and the events of [fragment], of the classes [types] holds by schema key, read a value their
     * writer leaves out.
     */
    fun problems(fragment: Manifest, types: Map<String, Class<*>>): List<Problem> = buildList {
        fun check(owner: String, kind: String, name: String, schema: String, writer: Writer) {
            val type = types[Manifest.schemaKey(schema)] ?: return
            addAll(problems("$owner $kind $name (${type.name})", type, writer))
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
     * Where [root], a payload [writer] writes, labelled [label], and each value type it reaches read a value [writer]
     * leaves out: each class once, at the first path that reaches it.
     */
    fun problems(label: String, root: Class<*>, writer: Writer): List<Problem> = buildList {
        val seen = HashSet<Class<*>>()
        WrittenTypes { step ->
            if (seen.add(step.type)) {
                unwritten(step.type, step.path.removePrefix("."), writer).forEach { add(Problem(writer, label, it)) }
            }
            false
        }.walk(root, "")
    }

    /** The failure of [problems]: for each writer, its payloads and why, then what to do. */
    fun problem(problems: List<Problem>): String =
        problems.groupBy { it.writer }.entries.joinToString(" ") { (writer, found) ->
            "${writer.payloads} whose classes read a value ${writer.writerName} leaves out: " +
                "${found.joinToString("; ")}. ${writer.consequence}; an @JsonAnySetter needs an @JsonAnyGetter that " +
                "gives its entries."
        }

    /** What [type], at [path], reads and [writer] leaves out: each property, and its `@JsonAnySetter`'s entries. */
    private fun unwritten(type: Class<*>, path: String, writer: Writer): List<String> {
        if (!isBean(type)) return emptyList()
        // A writer that cannot say the class's properties writes it as it says: unknown passes.
        val written = writer.written(type) ?: return emptyList()
        val config = writer.mapper.deserializationConfig()
        val introspector = config.classIntrospectorInstance()
        val javaType = config.constructType(type)
        val description = introspector.introspectForDeserialization(
            javaType,
            introspector.introspectClassAnnotations(javaType),
        )
        if (readWhole(description)) return emptyList()
        val builder = config.annotationIntrospector.findPOJOBuilder(config, description.classInfo)
        val read = builder?.let {
            introspector.introspectForDeserializationWithBuilder(config.constructType(it), description)
        } ?: description
        val ignored = config.getDefaultPropertyIgnorals(type, description.classInfo)
            ?.findIgnoredForDeserialization().orEmpty()
        val accounted = ignored + written
        // An unwrapped value's properties are written in place, and its class is walked as any value's.
        val properties = read.findProperties()
            .filter { JacksonReads.reads(it) && it.name !in accounted && !it.unwrapped(config) }
            .map { property -> "${at(path, property.name)}, ${siteOf(property, builder)}" }
        val entries = description.findAnySetterAccessor()?.let {
            val reads = "the entries the @JsonAnySetter of ${type.name} reads"
            if (path.isEmpty()) reads else "$path, $reads"
        }
        return properties + listOfNotNull(entries)
    }

    /** Whether [type] may be a bean of the payload's own: no primitive, enumeration, array or platform class. */
    private fun isBean(type: Class<*>): Boolean =
        !type.isPrimitive && !type.isEnum && !type.isArray && UNWALKED.none { type.name.startsWith(it) }

    /** [name] below [path], the root's own when [path] is empty. */
    private fun at(path: String, name: String): String = if (path.isEmpty()) name else "$path.$name"

    /** Whether a member of this property is unwrapped (`@JsonUnwrapped`), its value's properties written in place. */
    private fun BeanPropertyDefinition.unwrapped(config: DeserializationConfig): Boolean =
        listOfNotNull(constructorParameter, setter, field, getter)
            .any { config.annotationIntrospector.findUnwrappingNameTransformer(config, it) != null }

    /** Where [property] is read: a constructor's parameter, a setter, a field, or [builder]'s property. */
    private fun siteOf(property: BeanPropertyDefinition, builder: Class<*>?): String = when {
        builder != null -> "a property of its builder ${builder.name}"
        property.hasConstructorParameter() ->
            "a constructor parameter of ${property.constructorParameter.declaringClass.name}"
        property.hasSetter() -> "a setter of ${property.setter.declaringClass.name}"
        else -> "a field of ${property.field.declaringClass.name}"
    }

    /**
     * Whether [description]'s class is read otherwise than property by property, so no writer can see into it: by a
     * deserializer or a converter of its own, or through a delegating creator and no properties-based one, as Jackson
     * resolves its creators.
     */
    private fun readWhole(description: BeanDescription): Boolean {
        val deserialize = description.classInfo.getAnnotation(JsonDeserialize::class.java)
        val own = deserialize != null && (
            deserialize.using.java != ValueDeserializer.None::class.java ||
                deserialize.converter.java != Converter.None::class.java
            )
        val creators = description.potentialCreators
        return own || creators.hasDelegating() && !creators.hasPropertiesBased()
    }

    private val UNWALKED = WrittenShapes.UNWALKED_PACKAGES
}
