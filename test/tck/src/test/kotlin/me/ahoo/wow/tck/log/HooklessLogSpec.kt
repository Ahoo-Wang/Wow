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

package me.ahoo.wow.tck.log

import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.spi.log.EventLog
import me.ahoo.wow.spi.log.EventStreamRecord
import me.ahoo.wow.spi.log.LogEntry
import me.ahoo.wow.spi.snapshot.SnapshotStore

/**
 * An [EventLogSpec] that answers none of the hooks: what the kit's own tests extend, each with what it needs, to call
 * one case. Abstract, so that JUnit takes neither it nor its anonymous subclasses for a test class of every case.
 */
internal abstract class HooklessLogSpec : EventLogSpec() {
    override fun refused(stream: EventStreamRecord): EventStreamRecord? = null

    override fun unwritableType(context: String, partitions: Int, unwritable: AggregateType): EventLog? = null

    override fun failingReadAfterWrite(context: String, partitions: Int): EventLog? = null

    override fun losingAnswer(context: String, partitions: Int, lost: () -> Unit): EventLog? = null

    override fun disconnectingWrite(context: String, partitions: Int, disconnected: () -> Unit): EventLog? = null

    override suspend fun removeEntry(log: EventLog, entry: LogEntry): Boolean = false

    override val opensOneStorePerContext: Boolean = false

    override val requestKeySpansType: Boolean = true

    override fun holdingLog(context: String, partitions: Int, hold: () -> Unit): EventLog? = null

    override fun createSnapshots(context: String): SnapshotStore? = null
}
