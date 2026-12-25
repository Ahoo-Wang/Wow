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

package me.ahoo.wow.kernel

import io.github.oshai.kotlinlogging.KotlinLogging
import me.ahoo.wow.api.annotation.InternalWowApi
import me.ahoo.wow.api.naming.Escapes
import me.ahoo.wow.spi.snapshot.SnapshotRecord.Companion.WITHOUT
import tools.jackson.core.JsonParser
import tools.jackson.databind.BeanProperty
import tools.jackson.databind.DeserializationContext
import tools.jackson.databind.ObjectReader
import tools.jackson.databind.ValueDeserializer
import tools.jackson.databind.annotation.JsonDeserialize
import tools.jackson.databind.deser.DeserializationProblemHandler
import tools.jackson.databind.json.JsonMapper
import java.util.concurrent.ConcurrentHashMap

/** An [event] read without the fields of its record that [leftOut] names ([LeftOutFields]). */
internal class PartlyRead(val event: Any, val leftOut: Set<String>)

/** The field [name] of a record, which [owner], the class its event or a value in it is read into, neither knows nor gives up. */
@InternalWowApi
data class UnreadField(val owner: Class<*>, val name: String)

/**
 * The fields this node left out of the events it read because their classes do not know them: a node of a later
 * release wrote them, or an import did. A state computed from such an event is another one than the node that knows the
 * field computes, so it carries their names ([CachedState.leftOut]), and its fingerprint tells them ([mark]) wherever
 * the state is stored or published. Only a node that leaves out every one of them itself goes on from such a snapshot
 * ([EventCodec.lacksFields]).
 *
 * A name is `Event:Class.field`: the event by its name within its aggregate, and the full name of the class that lacks
 * the field, which tells two classes of one simple name in one event apart. A character the form itself uses is escaped
 * in each part ([Escapes]), so the text reads back one way, whatever a field is called.
 */
internal class LeftOutFields(private val mapper: JsonMapper) {
    /** The names this node left out itself so far, each with its event's full name ([heardAs]), at most [MAX_HEARD]. */
    private val heard = ConcurrentHashMap.newKeySet<String>()
    private val readFields = ReadFields(mapper)
    private val readers = ConcurrentHashMap<Class<*>, ObjectReader>()

    /**
     * The event of [type] in [body], read as its class reads it: the event alone, or a [PartlyRead] of it when its
     * class, or a class it holds, does not know a field. Nothing is made for an event read whole: every load and every
     * subscription reads through here. The first time this node meets a field, it warns of it.
     */
    fun read(model: AggregateModel<*>, type: EventType, body: String): Any {
        val read = readerFor(type.type).readValue<Any>(body)
        if (read !is Noted) {
            return read
        }
        val event = type.name.removePrefix("${model.type.context}.${model.type.name}.")
        val names = read.fields.mapTo(LinkedHashSet()) { field ->
            // A reader of the domain may name no bean: the event's class then.
            val owner = field.owner ?: type.type
            nameOf(event, owner, field.name).also { warnOnce(it, type, owner, field.name) }
        }
        return PartlyRead(read.value, names)
    }

    /** The fields [read] would leave out of the event of [type] in [body], for a tool: this node warns of none, nor keeps it. */
    fun unread(type: EventType, body: String): Set<UnreadField> {
        val read: Any = readerFor(type.type).readValue(body)
        if (read !is Noted) {
            return emptySet()
        }
        return read.fields.mapTo(LinkedHashSet()) { UnreadField(it.owner ?: type.type, it.name) }
    }

    private fun readerFor(type: Class<*>): ObjectReader = readers[type] ?: readers.computeIfAbsent(type) {
        mapper.readerFor(mapper.typeFactory.constructParametricType(Listened::class.java, mapper.constructType(it)))
            .withHandler(Listener)
    }

    /** Two aggregates may name an event alike. */
    private fun heardAs(type: EventType, name: String): String = "${type.name} $name"

    private fun warnOnce(name: String, type: EventType, owner: Class<*>, field: String) {
        if (heard.size < MAX_HEARD && heard.add(heardAs(type, name))) {
            logger.warn {
                "${type.name} holds the field $field, which this node's ${owner.name} does not know: a later release " +
                    "wrote it, or an import. The states computed here lack it, and a node that knows the field does " +
                    "not go on from their snapshots. Finish the upgrade; or, when no release is to read the field, " +
                    "name it in @JsonIgnoreProperties on ${owner.name}."
            }
        }
    }

    /**
     * Whether this node leaves out the field [name] of [model]'s events itself. The model says so, to a node that has
     * just started too: nothing it reads the event into, by its name today or a former one, reads a field so called
     * ([ReadFields]).
     *
     * But not of an event with upgrades: a node of an earlier revision may have written the name, and an upgrade may
     * give a class the field's value under another one, which nothing here tells. There, and where [ReadFields] has no
     * answer or another class of the event has a field so called, the node must have left out the very field itself, and
     * computes the state from the log until it did.
     */
    fun leavesOut(model: AggregateModel<*>, name: String): Boolean {
        val named = namedBy(model, name) ?: return false
        val type = named.type
        return heardAs(type, name) in heard || type.revision == 1 && readFields.leavesOut(type.type, named.field)
    }

    /**
     * [names], the fields the state of a snapshot this node goes on from lacks, but those the class that lacked them
     * gives up by name now ([ReadFields.givesUp]): no release is to read such a field, a replay here does not tell of
     * it, and the state is whole without it. Carried on, it would have every later snapshot of the aggregate say that
     * a field is missing, and be rebuilt, for as long as the state stays in the cache. A field this node merely does
     * not know is carried on, for the node that knows it.
     */
    fun carriedOn(model: AggregateModel<*>, names: Set<String>): Set<String> =
        if (names.isEmpty()) names else names.filterNotTo(LinkedHashSet()) { givesUp(model, it) }

    private fun givesUp(model: AggregateModel<*>, name: String): Boolean {
        val named = namedBy(model, name) ?: return false
        return readFields.givesUp(named.type.type, named.owner, named.field)
    }

    /** What a name says: the [type] [namedBy] finds its event at, the full name of its [owner], and its [field]. */
    private class Named(val type: EventType, val owner: String, val field: String)

    /** [name] taken apart; null when it has not the form of one, or [model] knows no such event. */
    private fun namedBy(model: AggregateModel<*>, name: String): Named? {
        val colon = name.indexOf(':')
        // The last dot: one within a field's name is escaped.
        val dot = name.lastIndexOf('.')
        if (colon < 0 || dot < colon) return null
        val event = Escapes.unescaped(name.substring(0, colon)) ?: return null
        val owner = Escapes.unescaped(name.substring(colon + 1, dot)) ?: return null
        val field = Escapes.unescaped(name.substring(dot + 1)) ?: return null
        val type = model.findEventType("${model.type.context}.${model.type.name}.$event")
            ?: model.findEventType(event)
            ?: return null
        return Named(type, owner, field)
    }

    companion object {
        /**
         * The most names a mark holds. A state computed without more is marked [MANY], which no node accepts, so every
         * load of it replays the log: far above the fields an aggregate's events ever dropped, and reached only when a
         * class reads as fields what were the keys of a map.
         */
        const val MAX_NAMES = 128

        /** The most names a node keeps: more are no fields of classes, but keys a class writes as fields. */
        private const val MAX_HEARD = 1_024

        /** What a mark's own form uses, and the blanks a reader of it may split at. */
        private const val RESERVED = "%:,* \t\r\n"

        private const val SEPARATOR = ", "

        /** What a mark holds in place of its names once there were more than [MAX_NAMES]. */
        val MANY = setOf("*")
        private val logger = KotlinLogging.logger {}

        /** The name of [field], which [owner] lacks, in [event]. */
        fun nameOf(event: String, owner: Class<*>, field: String): String =
            "${Escapes.escaped(event, RESERVED)}:${Escapes.escaped(owner.name, RESERVED)}." +
                Escapes.escaped(field, "$RESERVED.")

        /** [names] with [name], or [MANY] past [MAX_NAMES]. */
        fun plus(names: Set<String>, name: String): Set<String> = when {
            name in names || names == MANY -> names
            names.size == MAX_NAMES -> MANY
            else -> names + name
        }

        /**
         * Whether a state computed without [names] lacks less than one without [others]: a proper part of them, none at
         * all included. [MANY] is more than any names, and no less than itself. Neither of two that each lack a field
         * the other has lacks less, nor of two that call one field by a class's names before and after it moved.
         */
        fun fewer(names: Set<String>, others: Set<String>): Boolean = names != others && names != MANY &&
            (others == MANY || others.containsAll(names))

        /** [fingerprint] of a state computed without the fields [names]: `<fingerprint> without <name>, <name>`. */
        fun mark(fingerprint: String, names: Set<String>): String =
            if (names.isEmpty()) fingerprint else names.sorted().joinToString(SEPARATOR, fingerprint + WITHOUT)

        /** The fingerprint [marked] starts with. */
        fun fingerprintOf(marked: String): String = marked.substringBefore(WITHOUT)

        /** The names [marked] holds; none of a fingerprint without a mark. */
        fun namesOf(marked: String): Set<String> {
            val at = marked.indexOf(WITHOUT)
            return if (at < 0) emptySet() else marked.substring(at + WITHOUT.length).split(SEPARATOR).toSet()
        }
    }
}

/** A field [name] that [owner] does not know; null when the reader that told of it named no class. */
private class UnknownField(val owner: Class<*>?, val name: String)

/** A [value] read while the [Listener] heard of [fields]. */
private class Noted(val value: Any, val fields: List<UnknownField>)

/** What [ListenedReader] reads: a [T], or a [Noted] of it. */
@Suppress("unused") // T is the class read.
@JsonDeserialize(using = ListenedReader::class)
private class Listened<T>

/** Reads a value as its own class's reader does, and says what the [Listener] heard while it did. */
private class ListenedReader(private val reader: ValueDeserializer<Any>? = null) : ValueDeserializer<Any>() {
    override fun createContextual(ctxt: DeserializationContext, property: BeanProperty?): ValueDeserializer<*> =
        ListenedReader(ctxt.findRootValueDeserializer(ctxt.contextualType.containedType(0)))

    override fun deserialize(p: JsonParser, ctxt: DeserializationContext): Any? {
        val value = checkNotNull(reader).deserialize(p, ctxt)
        val heard = Listener.heardIn(ctxt) ?: return value
        return Noted(value, heard)
    }
}

/** Notes in the context of a read each field a class it reads does not know. */
private object Listener : DeserializationProblemHandler() {
    override fun handleUnknownProperty(
        ctxt: DeserializationContext,
        p: JsonParser,
        deserializer: ValueDeserializer<*>?,
        beanOrClass: Any?,
        propertyName: String,
    ): Boolean {
        val heard = heardIn(ctxt) ?: ArrayList<UnknownField>().also { ctxt.setAttribute(Listener, it) }
        heard += UnknownField(beanOrClass as? Class<*> ?: beanOrClass?.javaClass, propertyName)
        // Not handled: the read goes on as without this handler.
        return false
    }

    @Suppress("UNCHECKED_CAST") // The listener alone sets it.
    fun heardIn(ctxt: DeserializationContext): MutableList<UnknownField>? =
        ctxt.getAttribute(Listener) as MutableList<UnknownField>?
}
