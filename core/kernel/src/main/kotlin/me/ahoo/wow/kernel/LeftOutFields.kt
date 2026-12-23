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
import tools.jackson.databind.DeserializationContext
import tools.jackson.databind.ObjectReader
import tools.jackson.databind.ValueDeserializer
import tools.jackson.databind.deser.DeserializationProblemHandler
import tools.jackson.databind.json.JsonMapper
import java.util.concurrent.ConcurrentHashMap

/**
 * The fields this node left out of the events it read because their classes do not know them: a node of a later
 * release wrote them. A state computed from such an event is another one than the node that knows the field computes, so
 * it carries their names ([CachedState.leftOut]), and its fingerprint tells them ([mark]) wherever the state is stored
 * or published. Only a node that leaves out every one of them itself goes on from such a snapshot
 * ([EventCodec.lacksFields]).
 *
 * A name is `Event:Class.field`: the event by its name within its aggregate, and the full name of the class that lacks
 * the field, which tells two classes of one simple name in one event apart.
 */
internal class LeftOutFields(private val mapper: JsonMapper) {
    /** The names this node left out so far, at most [MAX_KNOWN]: one past them is heard and marked, never accepted. */
    private val known = ConcurrentHashMap.newKeySet<String>()

    /**
     * [reader], which reads an event of [type] as it did and tells [leftOut] the name of each field its class, or a
     * class it holds, does not know. The first time this node meets a field, it warns of it.
     */
    fun observing(
        reader: ObjectReader,
        model: AggregateModel<*>,
        type: EventType,
        leftOut: (String) -> Unit,
    ): ObjectReader = reader.withHandler(
        object : DeserializationProblemHandler() {
            override fun handleUnknownProperty(
                ctxt: DeserializationContext,
                p: JsonParser,
                deserializer: ValueDeserializer<*>?,
                beanOrClass: Any?,
                propertyName: String,
            ): Boolean {
                // A reader of the domain may name no bean: the event's class then.
                val bean = beanOrClass ?: type.type
                val owner = bean as? Class<*> ?: bean.javaClass
                val event = type.name.removePrefix("${model.type.context}.${model.type.name}.")
                leftOut("$event:${owner.name}.$propertyName".also { warnOnce(it, type.name, owner, propertyName) })
                // Not handled: the read goes on as without this handler.
                return false
            }
        },
    )

    private fun warnOnce(name: String, event: String, owner: Class<*>, field: String) {
        if (known.size < MAX_KNOWN && known.add(name)) {
            logger.warn {
                "$event holds the field $field, which this node's ${owner.name} does not know: a later release " +
                    "wrote it, or an import. The states computed here lack it, and a node that knows the field does " +
                    "not go on from their snapshots. Finish the upgrade; or, when no release is to read the field, " +
                    "name it in @JsonIgnoreProperties on ${owner.name}."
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
        /** The most names a mark holds: a state computed without more is marked [MANY], which no node accepts. */
        const val MAX_NAMES = 16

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
