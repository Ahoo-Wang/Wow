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

package me.ahoo.wow.runtime.access

import me.ahoo.wow.api.aggregate.AggregateRef
import me.ahoo.wow.spi.access.AccessStamp
import me.ahoo.wow.spi.access.AccessStamps
import me.ahoo.wow.spi.sink.Sink
import me.ahoo.wow.spi.state.StateEventRecord
import java.util.TreeMap

/** The attributes a store keeps with a stream or a state, and the version and claim epoch they are of. */
internal class HeldAccess(val access: Map<String, Any?>?, val asOf: Int, val epoch: Int) {
    /** Whether [stamp] is written over it: never one of an earlier version, or of an earlier claim at the same one. */
    fun takes(stamp: AccessStamp): Boolean = asOf < stamp.asOf || (asOf == stamp.asOf && epoch <= stamp.epoch)
}

private fun StateEventRecord.toHeld(): HeldAccess = HeldAccess(access, accessVersion ?: 0, accessEpoch)

private fun AccessStamp.toHeld(): HeldAccess = HeldAccess(access, asOf, epoch)

/**
 * An index of the streams as a Sink that stamps keeps it: a record whose attributes are not those of the stream before
 * it, or are of a later version than its own and than that stream's, is written with a stamp of the earlier ones.
 * [before] comes right before each stamp of a walk, a catch-up or a retry.
 */
internal class StampedIndex(private val before: suspend () -> Unit = {}) : Sink, AccessStamps {
    private val streams = HashMap<AggregateRef, TreeMap<Int, HeldAccess>>()

    override suspend fun write(records: List<StateEventRecord>) = records.forEach { record ->
        val held = streams.getOrPut(record.ref) { TreeMap() }
        val written = record.toHeld()
        held.putIfAbsent(record.version, written)
        val previous = held[record.version - 1]
        val owes = written.asOf > record.version && (previous?.asOf ?: 0) < written.asOf
        if (record.version > 1 && (owes || previous?.access != written.access)) {
            restamp(
                AccessStamp(
                    record.ref,
                    checkNotNull(written.access),
                    written.asOf,
                    written.epoch,
                    1,
                    record.version,
                ),
            )
        }
    }

    override suspend fun stamp(stamp: AccessStamp): Int = stampAll(listOf(stamp))

    override suspend fun stampAll(stamps: List<AccessStamp>): Int {
        before()
        return stamps.sumOf { restamp(it) }
    }

    private fun restamp(stamp: AccessStamp): Int {
        val held = streams[stamp.ref] ?: return 0
        val due = held.filter { (version, access) -> version in stamp.from until stamp.until && access.takes(stamp) }
        due.keys.forEach { held[it] = stamp.toHeld() }
        return due.size
    }

    /** The attributes of each stream of [ref] it holds, in version order. */
    fun history(ref: AggregateRef): List<Map<String, Any?>?> = streams[ref].orEmpty().values.map { it.access }
}

/**
 * The current state of each aggregate alone, as a warehouse's `_state` table keeps it ([AccessStamps.stampsHistory]):
 * the row of its last version written, which a stamp changes while that version is in its range.
 */
internal class StampedState(private val before: suspend () -> Unit = {}) : Sink, AccessStamps {
    private val rows = HashMap<AggregateRef, Pair<Int, HeldAccess>>()

    override val stampsHistory: Boolean get() = false

    override suspend fun write(records: List<StateEventRecord>) = records.forEach { record ->
        val written = record.toHeld()
        val row = rows[record.ref]
        val later = row == null || record.version > row.first
        val newer = row != null && record.version == row.first &&
            compareValuesBy(written, row.second, { it.asOf }, { it.epoch }) > 0
        if (later || newer) rows[record.ref] = record.version to written
    }

    override suspend fun stamp(stamp: AccessStamp): Int = stampAll(listOf(stamp))

    override suspend fun stampAll(stamps: List<AccessStamp>): Int {
        before()
        return stamps.count { restamp(it) }
    }

    private fun restamp(stamp: AccessStamp): Boolean {
        val (version, held) = rows[stamp.ref] ?: return false
        val takes = version in stamp.from until stamp.until && version <= stamp.asOf && held.takes(stamp)
        if (takes) rows[stamp.ref] = version to stamp.toHeld()
        return takes
    }

    /** The version of [ref]'s row and its attributes; null when it holds none. */
    fun row(ref: AggregateRef): Pair<Int, Map<String, Any?>?>? =
        rows[ref]?.let { (version, held) -> version to held.access }
}
