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

/**
 * The fields this node left out of the events it read because their classes do not know them: a node of a later
 * release wrote them, an import did, or an upgrade left them over. A state computed from such an event is another one
 * than the node that knows the field computes, so it carries their names ([CachedState.leftOut]), and its fingerprint
 * tells them ([mark]) wherever the state is stored or published. Only a node that leaves out every one of them itself
 * goes on from such a snapshot ([EventCodec.lacksFields]).
 *
 * A name is `Event:Class.field`: the event by its name within its aggregate, and the full name of the class that lacks
 * the field, which tells two classes of one simple name in one event apart.
 */
internal class LeftOutFields(private val mapper: JsonMapper) {
    /** The names this node left out so far, at most [MAX_KNOWN]: one past them is heard and marked, never accepted. */
    private val known = ConcurrentHashMap.newKeySet<String>()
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
            "$event:${owner.name}.${field.name}".also { warnOnce(it, type.name, owner, field.name) }
        }
        return PartlyRead(read.value, names)
    }

    private fun readerFor(type: Class<*>): ObjectReader = readers[type] ?: readers.computeIfAbsent(type) {
        mapper.readerFor(mapper.typeFactory.constructParametricType(Listened::class.java, mapper.constructType(it)))
            .withHandler(Listener)
    }

    private fun warnOnce(name: String, event: String, owner: Class<*>, field: String) {
        if (known.size < MAX_KNOWN && known.add(name)) {
            logger.warn {
                "$event holds the field $field, which this node's ${owner.name} does not know: a later release or an " +
                    "import wrote it, or an upgrade of the event left it over. The states computed here lack it, and a " +
                    "node that knows the field does not go on from their snapshots. Finish the upgrade; or, when no " +
                    "release is to read the field, name it in @JsonIgnoreProperties on ${owner.name}."
            }
        }
    }

    /**
     * Whether this node leaves out the field [name] of [model]'s events too: it met it, or its class names it in
     * `@JsonIgnoreProperties`, which no read tells of.
     */
    fun leavesOut(model: AggregateModel<*>, name: String): Boolean =
        name in known || ignoredByName(model, name).also { if (it) known += name }

    private fun ignoredByName(model: AggregateModel<*>, name: String): Boolean {
        val owner = try {
            Class.forName(name.substringAfter(':').substringBeforeLast('.'), false, model.stateType.classLoader)
        } catch (_: ClassNotFoundException) {
            return false
        } catch (_: LinkageError) {
            return false
        }
        val config = mapper.deserializationConfig()
        val annotated = config.classIntrospectorInstance().introspectClassAnnotations(mapper.constructType(owner))
        val ignored = config.getDefaultPropertyIgnorals(owner, annotated)?.findIgnoredForDeserialization()
        return ignored != null && name.substringAfterLast('.') in ignored
    }

    companion object {
        /**
         * The most names a mark holds. A state computed without more is marked [MANY], which no node accepts, so every
         * load of it replays the log: far above the fields an aggregate's events ever dropped, and reached only when a
         * class reads as fields what were the keys of a map.
         */
        const val MAX_NAMES = 128

        /** The most names a node keeps: more are no fields of classes, but keys a class writes as fields. */
        const val MAX_KNOWN = 1_024

        private const val WITHOUT = " without "
        private const val SEPARATOR = ", "
        private val MANY = setOf("*")
        private val logger = KotlinLogging.logger {}

        /** [names] with [name], or [MANY] past [MAX_NAMES]. */
        fun plus(names: Set<String>, name: String): Set<String> = when {
            name in names || names == MANY -> names
            names.size == MAX_NAMES -> MANY
            else -> names + name
        }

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

    override fun getNullValue(ctxt: DeserializationContext): Any? = checkNotNull(reader).getNullValue(ctxt)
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
