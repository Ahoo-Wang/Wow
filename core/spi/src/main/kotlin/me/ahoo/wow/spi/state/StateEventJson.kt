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

package me.ahoo.wow.spi.state

import me.ahoo.wow.spi.json.StrictReads
import tools.jackson.core.JsonGenerator
import tools.jackson.core.JsonParser
import tools.jackson.core.json.JsonGeneratorBase
import tools.jackson.databind.DeserializationContext
import tools.jackson.databind.JsonNode
import tools.jackson.databind.SerializationContext
import tools.jackson.databind.ValueDeserializer
import tools.jackson.databind.ValueSerializer
import tools.jackson.databind.exc.MismatchedInputException
import tools.jackson.databind.module.SimpleModule
import tools.jackson.databind.node.ObjectNode

/**
 * How Wow's JSON writes and reads a state event's [StateEventPayload] and [PublishedState]: `{name, revision, body}`
 * and `{version, schemaFingerprint, state}`, the fields in that order, as the envelope of a state event carries them.
 * An event's data is its `body`, as the log and the events query model name it; a record that names it otherwise is
 * refused, as one missing a field is. An event whose stored position is not its place in the record's events, as an
 * earlier one of its commit was retired, holds it in `index`, after `body`: an integer from 0, else it is refused;
 * absent or null otherwise. Each field is read as the kind it is written in, never coerced ([StrictReads]): a
 * `revision` of `1.9` or `"2"` is refused, and so is a `state` that is no JSON object, naming the field and quoting no
 * value. An event's `body` is any JSON value but null, as its class is written: an enumeration's event is a string.
 *
 * One made from its JSON text ([StateEventPayload.ofText], [PublishedState.ofText]) is written with that text as it is
 * ([JsonGenerator.writeRawValue]) when the generator writes JSON text to an output ([JsonGeneratorBase]): the codec's
 * own JSON, which the node holds already, is neither parsed nor written again. Any other generator gets the tree: a
 * token buffer (`valueToTree`, `convertValue`) would keep the text as an opaque raw value where its reader expects the
 * payload's object, and a binary format has no JSON text to embed. One made from a tree, as a received envelope's is,
 * is written from the tree, as before. A read always makes them from trees.
 */
internal object StateEventJson {
    val module: SimpleModule = SimpleModule("wow-state-event")
        .addSerializer(StateEventPayload::class.java, PayloadWriter)
        .addDeserializer(StateEventPayload::class.java, PayloadReader)
        .addSerializer(PublishedState::class.java, StateWriter)
        .addDeserializer(PublishedState::class.java, StateReader)

    private const val NAME = "name"
    private const val REVISION = "revision"
    private const val BODY = "body"
    private const val INDEX = "index"
    private const val VERSION = "version"
    private const val SCHEMA_FINGERPRINT = "schemaFingerprint"
    private const val STATE = "state"

    /** Writes the value of [name]: [text] as it is when there is one and [gen] writes JSON text, else [tree]. */
    private fun writeJson(
        gen: JsonGenerator,
        ctxt: SerializationContext,
        name: String,
        text: String?,
        tree: () -> JsonNode,
    ) {
        gen.writeName(name)
        if (text != null && gen is JsonGeneratorBase) gen.writeRawValue(text) else ctxt.writeValue(gen, tree())
    }

    /**
     * The JSON object [p] is at, read as a [target]; a value that is not one fails as Jackson fails an input that does
     * not match its type ([MismatchedInputException]).
     */
    private fun objectOf(p: JsonParser, ctxt: DeserializationContext, target: Class<*>): ObjectNode =
        StrictReads.objectOf(ctxt.readTree(p)) { kind ->
            throw MismatchedInputException.from(
                p,
                target,
                "A ${target.simpleName} is a JSON object, given JSON $kind.",
            )
        }

    /** [node]'s [field]; one absent or null fails as a missing creator property would. */
    private fun required(ctxt: DeserializationContext, node: JsonNode, field: String, target: Class<*>): JsonNode =
        node.get(field)?.takeUnless { it.isNull }
            ?: ctxt.reportInputMismatch(target, "A ${target.simpleName} names its $field.")

    /** The text [value], the [field] of an [owner], is. */
    private fun stringOf(p: JsonParser, value: JsonNode, owner: Class<*>, field: String): String =
        StrictReads.stringOf(value) { kind -> throw mismatch(p, owner, field, String::class.java, kind) }

    /** The `int` [value], the [field] of an [owner], is. */
    private fun intOf(p: JsonParser, value: JsonNode, owner: Class<*>, field: String): Int =
        StrictReads.intOf(value) { kind -> throw mismatch(p, owner, field, Int::class.java, kind) }

    /** The JSON object [value], the [field] of an [owner], is. */
    private fun objectFieldOf(p: JsonParser, value: JsonNode, owner: Class<*>, field: String): ObjectNode =
        StrictReads.objectOf(value) { kind -> throw mismatch(p, owner, field, ObjectNode::class.java, kind) }

    /** The failure of an [owner]'s [field], read as [target], that holds a value of [kind]: it quotes no value. */
    private fun mismatch(
        p: JsonParser,
        owner: Class<*>,
        field: String,
        target: Class<*>,
        kind: String,
    ): MismatchedInputException =
        MismatchedInputException.from(
            p,
            target,
            "Cannot read $field as ${target.simpleName}, given JSON $kind.",
        ).apply { prependPath(owner, field) }

    private object PayloadWriter : ValueSerializer<StateEventPayload>() {
        override fun serialize(value: StateEventPayload, gen: JsonGenerator, ctxt: SerializationContext) {
            gen.writeStartObject(value)
            gen.writeStringProperty(NAME, value.name)
            gen.writeNumberProperty(REVISION, value.revision)
            writeJson(gen, ctxt, BODY, value.bodyText) { value.body }
            value.index?.let { gen.writeNumberProperty(INDEX, it) }
            gen.writeEndObject()
        }
    }

    private object PayloadReader : ValueDeserializer<StateEventPayload>() {
        override fun deserialize(p: JsonParser, ctxt: DeserializationContext): StateEventPayload {
            val type = StateEventPayload::class.java
            val node = objectOf(p, ctxt, type)
            return StateEventPayload(
                stringOf(p, required(ctxt, node, NAME, type), type, NAME),
                intOf(p, required(ctxt, node, REVISION, type), type, REVISION),
                required(ctxt, node, BODY, type),
                indexOf(p, ctxt, node),
            )
        }

        /** [node]'s `index`, null when absent or null; one that is no integer from 0 is refused, never coerced. */
        private fun indexOf(p: JsonParser, ctxt: DeserializationContext, node: JsonNode): Int? {
            val type = StateEventPayload::class.java
            val value = node.get(INDEX)?.takeUnless { it.isNull } ?: return null
            val index = intOf(p, value, type, INDEX)
            if (index >= 0) {
                return index
            }
            return ctxt.reportInputMismatch(type, "A StateEventPayload's index is an integer from 0.")
        }
    }

    private object StateWriter : ValueSerializer<PublishedState>() {
        override fun serialize(value: PublishedState, gen: JsonGenerator, ctxt: SerializationContext) {
            gen.writeStartObject(value)
            gen.writeNumberProperty(VERSION, value.version)
            gen.writeStringProperty(SCHEMA_FINGERPRINT, value.schemaFingerprint)
            writeJson(gen, ctxt, STATE, value.stateText) { value.state }
            gen.writeEndObject()
        }
    }

    private object StateReader : ValueDeserializer<PublishedState>() {
        override fun deserialize(p: JsonParser, ctxt: DeserializationContext): PublishedState {
            val type = PublishedState::class.java
            val node = objectOf(p, ctxt, type)
            return PublishedState(
                intOf(p, required(ctxt, node, VERSION, type), type, VERSION),
                stringOf(p, required(ctxt, node, SCHEMA_FINGERPRINT, type), type, SCHEMA_FINGERPRINT),
                objectFieldOf(p, required(ctxt, node, STATE, type), type, STATE),
            )
        }
    }
}
