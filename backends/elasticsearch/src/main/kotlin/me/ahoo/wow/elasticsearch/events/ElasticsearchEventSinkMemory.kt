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

package me.ahoo.wow.elasticsearch.events

import me.ahoo.wow.api.aggregate.AggregateRef
import me.ahoo.wow.elasticsearch.events.ElasticsearchEventDocuments.Stamped
import me.ahoo.wow.spi.access.AccessStamp
import me.ahoo.wow.spi.state.StateEventRecord

/**
 * Bounded LRU memory of the last [Head] written per aggregate by [ElasticsearchEventSink], guarded by its own lock so
 * concurrent writes and external [ElasticsearchEventSink.stampAll] calls coordinate safely without masking unstamped
 * historical documents.
 */
internal class ElasticsearchEventSinkMemory(private val capacity: Int) {
    /**
     * The last record this Sink wrote of an aggregate: its [version], and the attributes the documents up to it hold,
     * [stamped]. Null while they may still owe a stamp: one is being written over them, one was cut short, or one from
     * elsewhere ([ElasticsearchEventSink.stampAll]) reached below the record. The next record then stamps the whole
     * history, whatever the document before it holds.
     *
     * A head is replaced, never changed, so who put one there tells by its identity whether another write or stamp has
     * come since.
     */
    internal class Head(val version: Int, val stamped: Stamped?) {
        /**
         * Whether, once [stamp] is written, the document of [version] tells what those before it hold: the stamp covers
         * all of them, and none of them held a later one's attributes that it passed over.
         */
        fun toldBy(stamp: AccessStamp): Boolean =
            stamped != null && stamp.from <= 1 && version < stamp.until && !stamped.isAfter(stamp.asOf, stamp.epoch)
    }

    private val last = object : LinkedHashMap<AggregateRef, Head>(INITIAL, LOAD, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<AggregateRef, Head>) = size > capacity
    }

    /**
     * What the documents before each of [firsts] hold, of the aggregates this Sink remembers: the attributes of the
     * record right before it, or null where a stamp may be owed, whatever version it was cut short at. In the same step
     * each of the [claimed] heads takes its place, but where a later version's owes a stamp: that one is put anew, and
     * owes it still. So a stamp or a write that comes between is noticed by [remember].
     */
    fun claim(
        firsts: List<StateEventRecord>,
        claimed: Map<AggregateRef, Head>,
    ): MutableMap<AggregateRef, Stamped?> = synchronized(last) {
        val before = HashMap<AggregateRef, Stamped?>()
        // Every head is read before a claim is put, which may evict the head of an aggregate still to come.
        firsts.map { it to last[it.ref] }.forEach { (first, head) ->
            val claim = claimed.getValue(first.ref)
            if (head != null && (head.stamped == null || head.version == first.version - 1)) {
                before[first.ref] = head.stamped
            }
            // A lower-version replay must not clear doubt that a higher-version write left unresolved.
            last[first.ref] = if (head != null && head.stamped == null && claim.version < head.version) {
                Head(head.version, null)
            } else {
                claim
            }
        }
        before
    }

    /** Remembers that the documents up to each of [claimed] hold what [held] says, unless its place was taken since. */
    fun remember(claimed: Map<AggregateRef, Head>, held: Map<AggregateRef, Stamped?>) = synchronized(last) {
        claimed.forEach { (ref, claim) ->
            if (last[ref] === claim) last[ref] = Head(claim.version, checkNotNull(held[ref]))
        }
    }

    /**
     * Each head at or above the first version one of [stamps] covers owes a stamp from now on. Returns those, as they
     * are now, whose documents tell what the ones before them hold once the stamps are written ([Head.toldBy]).
     */
    fun doubt(stamps: List<AccessStamp>): Map<AggregateRef, Head> = synchronized(last) {
        val told = HashMap<AggregateRef, Head>()
        stamps.forEach { stamp ->
            val head = last[stamp.ref]
            if (head != null && stamp.from <= head.version) {
                val doubted = Head(head.version, null)
                last[stamp.ref] = doubted
                if (head.toldBy(stamp)) told[stamp.ref] = doubted
            }
        }
        told
    }

    /** Forgets each of [heads] that is still there: the next record goes by its document. */
    fun forget(heads: Map<AggregateRef, Head>) = synchronized(last) {
        heads.forEach { (ref, head) -> if (last[ref] === head) last.remove(ref) }
    }

    /**
     * Forgets every head: the index went missing, and the documents of the one that comes back, restored from a backup
     * perhaps, may hold less than these say. The next record of each aggregate goes by its document.
     */
    fun forgetAll() = synchronized(last) { last.clear() }

    private companion object {
        private const val INITIAL = 16
        private const val LOAD = 0.75f
    }
}

/** What a document holds, and whether it was written over since its `create`. */
internal class HeldStreamStamp(val stamped: Stamped, private val rewritten: Boolean) {
    /**
     * Whether this document, the last before a record of [version], tells whether those before it owe a stamp. One
     * as its write created it does: the write returned once those before it held its attributes too, or later ones.
     * So does one of an earlier version, by the attributes its own commit left. One that a stamp gave the
     * attributes of [version] or a later one does not, since a stamp passes over a document not written yet: those
     * before it are read, and stamped where they owe.
     */
    fun tellsOfEarlier(version: Int): Boolean = !rewritten || stamped.asOf == null || stamped.asOf < version
}
