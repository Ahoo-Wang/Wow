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

package me.ahoo.wow.cocache

import io.github.oshai.kotlinlogging.KotlinLogging
import me.ahoo.wow.cocache.api.StateKey
import me.ahoo.wow.spi.sink.Sink
import me.ahoo.wow.spi.state.StateEventRecord
import tools.jackson.databind.DatabindException
import tools.jackson.databind.JsonNode
import tools.jackson.databind.node.ArrayNode
import tools.jackson.databind.node.ObjectNode
import java.util.concurrent.atomic.AtomicBoolean

/**
 * The sink that writes one aggregate type's states into its cache: each commit, in version order per aggregate, its
 * state after the commit as the view [viewType], or its tombstone when the commit deleted it ([StateViewWriter]). It
 * runs as a sink subscription of the owner's node, so it checkpoints, retries and parks as every subscription does,
 * and a record written again changes nothing.
 *
 * The cache holds what a read of the owner returns, as a miss loads it: each state is masked by [mask], the node's
 * mask of the type's states ([me.ahoo.wow.spi.read.StateMasks]), on a copy of the record's tree, which other
 * subscriptions of the record read too: a write-only property removed, and what the schema does not describe left out
 * as a read leaves it (#7827). A state its mask changed nothing of is read from the record's tree; a type whose schema
 * masks and leaves out nothing has no mask, and its states are written as they are, with no copy.
 *
 * A masked state the view no longer reads, where it reads once what the mask left out is put back (the masked values
 * still masked), holds a value the mask left out that the view requires: Wow's JSON writes it otherwise than the
 * schema describes. A read of the owner leaves the same value out, so a miss fails as that read does. The sink evicts
 * the key ([StateViewWriter.evict]) rather than cache the stored value or park: every read of the key then loads from
 * the owner, never an earlier state, which the evicted version fences out. One WARN line says so for the view; each
 * read that misses fails at the owner, and the masks' own WARN line names the path once.
 * Any other failure to read the view fails the write as before, a value the view cannot hold once masked among them.
 */
internal class StateViewSink<V : Any>(
    private val viewType: Class<V>,
    private val writer: StateViewWriter<V>,
    private val mask: ((JsonNode) -> JsonNode?)?,
) : Sink {
    private val codec = StateViewCodec(viewType)

    /** Whether the WARN of an evicted state was written. */
    private val told = AtomicBoolean()

    override suspend fun write(records: List<StateEventRecord>) {
        records.forEach { record ->
            val key = StateKey(record.ref.tenantId, record.ref.id)
            if (record.deleted) {
                writer.delete(key, record.version)
            } else {
                val state = checkNotNull(record.state) { "The state of ${record.id} is left out of its record." }.state
                val tree = mask?.invoke(state.deepCopy())
                val view = if (tree == null) codec.viewOf(state) else masked(state, tree)
                if (view == null) writer.evict(key) else writer.write(key, view, record.version)
            }
        }
    }

    /**
     * The view of [masked], [state] masked; null when the mask left out a value the view requires (see the class), its
     * root among them. A view [state] does not read either fails as it did, and so does one that what was left out does
     * not explain.
     */
    private fun masked(state: JsonNode, masked: JsonNode): V? {
        if (masked.isNull) {
            codec.viewOf(state)
        } else {
            try {
                return codec.viewOf(masked)
            } catch (failure: DatabindException) {
                val restored = masked.deepCopy()
                if (!restore(state, restored)) throw failure
                try {
                    codec.viewOf(restored)
                } catch (_: DatabindException) {
                    throw failure
                }
            }
        }
        if (told.compareAndSet(false, true)) {
            log.warn {
                "The state view cache of ${viewType.name} evicts a state its mask left a value out of that the view " +
                    "requires: its schema does not describe what is stored there."
            }
        }
        return null
    }

    override fun toString(): String = "StateViewSink($writer)"

    private companion object {
        private val log = KotlinLogging.logger(StateViewSink::class.java.name)

        /**
         * [masked] with each value [stored] holds that it lacks put back: a property, an element answered `null`;
         * whether it put one back. A value it masked stays masked.
         */
        fun restore(stored: JsonNode, masked: JsonNode): Boolean = when {
            stored is ObjectNode && masked is ObjectNode -> restoreProperties(stored, masked)
            stored is ArrayNode && masked is ArrayNode && stored.size() == masked.size() -> restoreElements(
                stored,
                masked
            )
            else -> false
        }

        private fun restoreProperties(stored: ObjectNode, masked: ObjectNode): Boolean {
            var restored = false
            for ((name, value) in stored.properties()) {
                val left = masked.get(name)
                if (left == null) masked.set(name, value.deepCopy())
                restored = left == null || restore(value, left) || restored
            }
            return restored
        }

        private fun restoreElements(stored: ArrayNode, masked: ArrayNode): Boolean {
            var restored = false
            for (index in 0 until stored.size()) {
                val left = masked[index]
                val nulled = left.isNull && !stored[index].isNull
                if (nulled) masked.set(index, stored[index].deepCopy())
                restored = nulled || restore(stored[index], left) || restored
            }
            return restored
        }
    }
}
