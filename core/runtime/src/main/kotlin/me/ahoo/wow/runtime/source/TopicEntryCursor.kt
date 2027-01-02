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

package me.ahoo.wow.runtime.source

import io.github.oshai.kotlinlogging.KLogger
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import me.ahoo.wow.kernel.FailureReasons
import me.ahoo.wow.runtime.subscription.PassedOverMessage
import me.ahoo.wow.runtime.subscription.SourcedEntry
import me.ahoo.wow.runtime.subscription.UndecodableMessage
import me.ahoo.wow.spi.log.LogPosition
import me.ahoo.wow.spi.observation.ObservedEvent
import me.ahoo.wow.spi.observation.Observer
import me.ahoo.wow.spi.redacted
import me.ahoo.wow.spi.transport.AdvancedTo
import me.ahoo.wow.spi.transport.PartitionedSource
import me.ahoo.wow.spi.transport.ReadPosition
import me.ahoo.wow.spi.transport.SourceGap
import me.ahoo.wow.spi.transport.SourceMessage

/**
 * Shared topic-partition cursor progression for [TopicEntries] and [me.ahoo.wow.runtime.command.MessageEntries]:
 * normalizes [ReadPosition] when a source reports no topic incarnation, maps [SourceMessage], [AdvancedTo], and
 * [SourceGap] signals into [SourcedEntry] flows (reporting a trimmed first read through [beginnings]), and converts
 * undecodable records into parked [UndecodableMessage] or [PassedOverMessage] entries with redacted error logging.
 */
internal class TopicEntryCursor(
    private val topic: String,
    private val source: PartitionedSource,
    private val beginnings: TopicBeginnings,
    private val observer: Observer,
    private val kindLabel: String,
    private val logger: KLogger,
    private val incarnationOf: () -> String?,
) {
    /** Tails [partition] from [from], decoding messages with [entryOf] and forwarding advance and gap signals. */
    fun tail(
        partition: Int,
        from: ReadPosition,
        entryOf: (Int, SourceMessage) -> SourcedEntry,
    ): Flow<SourcedEntry> = flow {
        var first = from is ReadPosition.First
        source.read(topic, partition, positioned(from)).collect { signal ->
            when (signal) {
                is SourceMessage -> {
                    first = false
                    emit(entryOf(partition, signal))
                }
                is AdvancedTo -> {
                    first = false
                    if (signal.next > 0L) {
                        emit(PassedOverMessage.entryOf(LogPosition(partition, signal.next), signal.leaderEpoch))
                    }
                }
                is SourceGap -> {
                    if (first) {
                        first = false
                        beginnings.trimmedTo(partition, signal.next)
                    }
                    emit(PassedOverMessage.entryOf(LogPosition(partition, signal.next), null, clearLeaderEpoch = true))
                }
            }
        }
    }

    /** Strips any persisted leader epoch when the source reports no topic incarnation, avoiding broker stalls. */
    internal fun positioned(from: ReadPosition): ReadPosition = when (from) {
        is ReadPosition.First -> from
        is ReadPosition.Resume ->
            if (incarnationOf() != null || from.leaderEpoch == null) from else ReadPosition.Resume.of(from.offset)
    }

    /** The entry of an undecodable [message]: its aggregate's when its key names one, else a [PassedOverMessage]'s. */
    fun undecodable(partition: Int, message: SourceMessage, failure: Exception): SourcedEntry {
        val ref = UndecodableMessage.refOf(message.key)
        observer.observed(ObservedEvent.Undecodable(topic, partition, message.offset, parked = ref != null))
        val at = "offset ${message.offset} of partition $partition of $topic"
        val position = LogPosition(partition, message.offset + 1)
        val reason = FailureReasons.DEFAULT.reasonOf(failure)
        if (ref == null) {
            // No application code runs here: the failure is a codec's, whose message may quote the record.
            logger.error(failure.redacted()) {
                "Passing over $at: it holds no $kindLabel this version reads, nor a key ($reason)."
            }
            return PassedOverMessage.entryOf(position, message.leaderEpoch)
        }
        logger.error(failure.redacted()) {
            "Parking $ref at $at: it holds no $kindLabel this version reads ($reason)."
        }
        return UndecodableMessage.entryOf(ref, position, failure, leaderEpoch = message.leaderEpoch)
    }
}
