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
import me.ahoo.wow.spi.sink.CommitMark
import me.ahoo.wow.spi.sink.MarkingSink
import me.ahoo.wow.spi.state.StateEventRecord
import tools.jackson.databind.DatabindException
import tools.jackson.databind.JsonNode
import tools.jackson.databind.node.ArrayNode
import tools.jackson.databind.node.ObjectNode
import java.time.Clock
import java.time.Duration
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.abs

/**
 * The sink that writes one aggregate type's states into its cache: each commit, in version order per aggregate, its
 * masked JSON state after the commit (validated against [viewType]), or its tombstone when the commit deleted it
 * ([StateViewWriter]). It runs as a sink subscription of the owner's node, so it checkpoints, retries and parks as
 * every subscription does; a record written again never puts an older state back, and a late one evicts the key. Before
 * each record the subscription has the cache name its commit ([mark]), so that a node can tell a cache that holds a
 * history its log lost ([StateViewMarks]).
 *
 * A reader's fill lives for [StateViewCaches.FILL_TTL] (ten seconds) at most (#10448). Once a fill has expired, nothing
 * in the cache keeps an older write out, so a commit that reaches the sink at least [LATE] (half of
 * [StateViewCaches.FILL_TTL], five seconds) after or ahead of when it was written ([StateEventRecord.writtenAt]) is not
 * written: the sink evicts the key ([StateViewWriter.evict]) instead, leaving five seconds of margin shared by clock
 * skew and write latency (#10621). Evicting clears any older state written on time while never putting an older state
 * or tombstone back over an expired fill; the next read loads the state the owner's queries answer. View validation
 * runs before the age check so a parked unreadable state still fails on retry rather than evicting silently.
 *
 * The cache holds what a read of the owner returns, as a miss loads it: each state is masked by [mask], the node's
 * mask of the type's states ([me.ahoo.wow.spi.read.StateMasks]), on a copy of the record's tree, which other
 * subscriptions of the record read too: a write-only property removed, and what the schema does not describe left out
 * as a read leaves it (#7827). A state its mask changed nothing of is written directly from the record's tree without
 * round-tripping through [viewType]; a type whose schema masks and leaves out nothing has no mask, and its states are
 * written as they are, with no copy.
 *
 * During a rolling upgrade between minors, a record committed by a different minor carries a
 * [me.ahoo.wow.spi.state.PublishedState.schemaFingerprint] different from this node's [schemaFingerprint]. Applying an
 * older node's [mask] or view to a newer minor's state could strip additive fields or write a newly `@Sensitive` field
 * unmasked and lock that version in Redis. Instead, the sink evicts the key ([StateViewWriter.evict]) and logs once at
 * WARN, letting readers load the complete masked JSON from a matching owner. So it does with a state computed without
 * fields of its events, whose fingerprint names them: another node may compute another state.
 *
 * A masked state the view no longer reads, where it reads once what the mask left out is put back (the masked values
 * still masked), holds a value the mask left out that the view requires: either a write-only property the view
 * requires (which no read answers: drop the field from the view), or a stored value Wow's JSON writes otherwise than
 * the schema describes. A read of the owner leaves the same value out, so a miss fails as that read does. The sink
 * evicts the key ([StateViewWriter.evict]) rather than cache the stored value or park: every read of the key then
 * loads from the owner, never an earlier state, which the evicted version fences out ([StateViewWriter.evict] says how
 * long). One WARN line says so for the view; each read that misses fails at the owner, and for an undescribed value
 * the masks' own WARN line names the path once. Any other failure to read the view fails the write as before, a value
 * the view cannot hold once masked among them.
 */
internal class StateViewSink<V : Any>(
    private val viewType: Class<V>,
    private val writer: StateViewWriter<V>,
    private val mask: ((JsonNode) -> JsonNode?)?,
    private val clock: Clock,
    private val schemaFingerprint: String? = null,
) : MarkingSink {
    private val codec = StateViewCodec(viewType)

    /** Whether the WARN of an evicted state missing a required value was written. */
    private val told = AtomicBoolean()

    /** Whether the WARN of a schema fingerprint mismatch was written. */
    private val toldSchema = AtomicBoolean()

    override val remedy: String get() = writer.marks.remedy

    override suspend fun mark(mark: CommitMark) = writer.marks.put(mark)

    override suspend fun markIn(partition: Int): CommitMark? = writer.marks.of(partition)

    override suspend fun write(records: List<StateEventRecord>) {
        records.forEach { record ->
            val key = StateKey(record.ref.tenantId, record.ref.id)
            if (record.deleted) {
                if (isLate(record)) writer.evict(key) else writer.delete(key, record.version)
            } else {
                val published = checkNotNull(record.state) { "The state of ${record.id} is left out of its record." }
                if (schemaFingerprint != null && published.schemaFingerprint != schemaFingerprint) {
                    evictOnSchemaMismatch(key, published.schemaFingerprint)
                    return@forEach
                }
                val state = published.state
                val tree = mask?.invoke(state.deepCopy())
                val cached = if (tree == null) {
                    codec.viewOf(state)
                    state
                } else {
                    masked(state, tree)
                }
                if (cached == null || isLate(record)) {
                    writer.evict(key)
                } else {
                    writer.writeRaw(key, cached, record.version)
                }
            }
        }
    }

    /**
     * Whether [record] reached the sink too far from when it was written ([StateEventRecord.writtenAt]) to write
     * safely: a reader's fill lives for [StateViewCaches.FILL_TTL], so half of that leaves five seconds shared by clock
     * skew and write latency before an older state could land after a fill ends, and also guards future-dated commits
     * (such as simulated schedule runs).
     */
    private fun isLate(record: StateEventRecord): Boolean = abs(clock.millis() - record.writtenAt) >= LATE.toMillis()

    private suspend fun evictOnSchemaMismatch(key: StateKey, recordFingerprint: String) {
        if (toldSchema.compareAndSet(false, true)) {
            log.warn {
                "The state view cache of ${viewType.name} evicts a state whose schema fingerprint $recordFingerprint " +
                    "differs from this node's $schemaFingerprint: a reader will load the state from a matching owner."
            }
        }
        writer.evict(key)
    }

    /**
     * The masked JSON [masked] of [state] once confirmed readable by [viewType]; null when the mask left out a value
     * the view requires (see the class), its root among them. A view [state] does not read either fails as it did, and
     * so does one that what was left out does not explain.
     */
    private fun masked(state: JsonNode, masked: JsonNode): JsonNode? {
        if (masked.isNull) {
            codec.viewOf(state)
        } else {
            try {
                codec.viewOf(masked)
                return masked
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
                    "requires: either the view requires a write-only property the mask removes (drop the field from " +
                    "the view), or the schema does not describe what is stored there."
            }
        }
        return null
    }

    override fun toString(): String = "StateViewSink($writer)"

    companion object {
        /**
         * The age at which a commit is no longer written to the cache and instead evicts the key (#10621): half of a
         * reader fill's maximum lifetime ([StateViewCaches.FILL_TTL]), leaving five seconds for clock skew and write
         * latency before an older state could land after a fill expires.
         */
        internal val LATE: Duration = StateViewCaches.FILL_TTL.dividedBy(2)

        private val log = KotlinLogging.logger(StateViewSink::class.java.name)

        /**
         * [masked] with each value [stored] holds that it lacks put back: a property, an element answered `null`;
         * whether it put one back. A value it masked stays masked.
         */
        private fun restore(stored: JsonNode, masked: JsonNode): Boolean = when {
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
