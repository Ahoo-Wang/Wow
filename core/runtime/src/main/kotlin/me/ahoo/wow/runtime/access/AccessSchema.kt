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

import me.ahoo.wow.api.annotation.InternalWowApi
import me.ahoo.wow.kernel.AggregateModel
import me.ahoo.wow.spi.access.AccessStamp
import me.ahoo.wow.spi.access.AccessStamps
import me.ahoo.wow.spi.log.EventStreamRecord
import java.security.MessageDigest

/**
 * The attributes the streams of an aggregate's history up to [version] hold at claim [epoch]: what a stamp wrote there,
 * or the stream at [version] carries. A stamp ends before the history does where a later stream is not to be stamped
 * yet ([AccessRestamps]).
 */
@InternalWowApi
class Stamped(val version: Int, val access: Map<String, Any?>, val epoch: Int = 0)

/**
 * The access schema of an aggregate type: what its streams' attributes are derived as, the declared ones by name, each
 * with the kind of its stored values and whether it holds many (`department:string,teams:string[]`), empty for none,
 * then the revision of how they are derived when it is raised ([AggregateModel.accessRevision]):
 * `department:string;revision=2`, `revision=2` with no declared attribute. The built-in owner and space are of every
 * schema. A walk is claimed for each schema ([AccessWalking]), so a raised revision walks the history again, though
 * the attributes are declared as they were.
 */
@InternalWowApi
object AccessSchema {
    fun of(model: AggregateModel<*>): String {
        val attributes = model.accessAttributes.sortedBy { it.name }.joinToString(",") {
            "${it.name}:${kindOf(it.type)}${if (it.multiple) "[]" else ""}"
        }
        val revision = model.accessRevision.takeIf { it != 1 }?.let { "revision=$it" }
        return listOfNotNull(attributes.ifEmpty { null }, revision).joinToString(";")
    }

    /** A short hash of [schema], for a name. */
    fun hashOf(schema: String): String =
        MessageDigest.getInstance("SHA-256").digest(schema.toByteArray()).take(HASH_BYTES)
            .joinToString("") { "%02x".format(it) }

    private fun kindOf(type: Class<*>): String = when {
        type.isEnum -> "enum"
        type == String::class.java -> "string"
        type == Boolean::class.javaObjectType -> "boolean"
        else -> "integer"
    }

    private const val HASH_BYTES = 8
}

/**
 * Writes [stamps] together ([AccessStamps.stampAll]), in writes of at most [batch] streams each: a stamp of more is cut
 * into chunks of [batch], each written whole in one write. Returns the streams stamped.
 */
@InternalWowApi
suspend fun AccessStamps.stampAllIn(stamps: List<AccessStamp>, batch: Int): Int {
    require(batch >= 1) { "A write stamps at least one stream." }
    if (!stampsHistory) {
        return stamps.chunked(batch).sumOf { stampAll(it) }
    }
    val chunks = stamps.flatMap { stamp ->
        (stamp.from until stamp.until step batch).map { from ->
            stamp.copy(from = from, until = minOf(from + batch, stamp.until))
        }
    }
    var written = 0
    var bulk = ArrayList<AccessStamp>()
    var streams = 0
    chunks.forEach { chunk ->
        val size = chunk.until - chunk.from
        if (bulk.isNotEmpty() && streams + size > batch) {
            written += stampAll(bulk)
            bulk = ArrayList()
            streams = 0
        }
        bulk += chunk
        streams += size
    }
    if (bulk.isNotEmpty()) {
        written += stampAll(bulk)
    }
    return written
}

/** Writes [stamp], at most [batch] of its streams in each write; returns the streams stamped. */
internal suspend fun AccessStamps.stampIn(stamp: AccessStamp, batch: Int): Int =
    (stamp.from until stamp.until step batch).sumOf { from ->
        stamp(stamp.copy(from = from, until = minOf(from + batch, stamp.until)))
    }

/** Tracks whether every stream observed while replaying a history already holds a target stamp at or above `(asOf, epoch)`. */
internal class HistoryStampState {
    private var firstAccess: Map<String, Any?>? = null
    private var seenAny = false
    private var uniformAccess = true
    private var minVersion = Int.MAX_VALUE
    private var minEpoch = Int.MAX_VALUE

    fun observe(stream: EventStreamRecord) {
        if (!seenAny) {
            firstAccess = stream.access
            seenAny = true
        } else if (stream.access != firstAccess) {
            uniformAccess = false
        }
        val version = stream.accessVersion ?: 0
        val epoch = stream.accessEpoch
        if (version < minVersion || (version == minVersion && epoch < minEpoch)) {
            minVersion = version
            minEpoch = epoch
        }
    }

    fun alreadyCurrent(stamp: AccessStamp): Boolean =
        seenAny &&
            uniformAccess &&
            firstAccess == stamp.access &&
            (minVersion > stamp.asOf || (minVersion == stamp.asOf && minEpoch >= stamp.epoch))
}
