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

package me.ahoo.wow.tck

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.asFlow
import kotlinx.coroutines.flow.emptyFlow
import me.ahoo.wow.api.aggregate.AggregateRef
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.spi.access.AccessStamp
import me.ahoo.wow.spi.access.AccessWalk
import me.ahoo.wow.spi.access.AccessWalks
import me.ahoo.wow.spi.access.AggregatePage
import me.ahoo.wow.spi.access.ClaimedLog
import me.ahoo.wow.spi.log.AggregateTail
import me.ahoo.wow.spi.log.AppendOutcome
import me.ahoo.wow.spi.log.CreationClaim
import me.ahoo.wow.spi.log.EventLog
import me.ahoo.wow.spi.log.EventStreamRecord
import me.ahoo.wow.spi.log.KeyChanges
import me.ahoo.wow.spi.log.LogEntry
import me.ahoo.wow.spi.log.LogPosition
import me.ahoo.wow.spi.log.Partitioner
import me.ahoo.wow.spi.log.RequestLookup
import me.ahoo.wow.tck.log.EventLogSpec
import me.ahoo.wow.tck.log.HooklessLogSpec
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.opentest4j.TestAbortedException

/**
 * Verifies the [EventLogSpec] access-walk paging case (#9111): compliant logs using their own ascending key orders
 * (`(id, tenant)`, `(tenant, id)`, or `(partition, id, tenant)`) pass, while logs that page in reverse order, change
 * order across page sizes, skip on cursor resume, reorder on later appends, or loop cursors fail.
 */
class EventLogAccessPagingTest {
    private enum class Mode {
        ID_TENANT,
        TENANT_ID,
        PARTITION_ID_TENANT,
        REVERSED,
        UNSTABLE_LIMIT,
        SKIPPING_RESUME,
        APPEND_REORDERS,
        NON_TERMINATING,
    }

    private class FakeWalkLog(
        override val partitions: Int,
        private val mode: Mode,
    ) : EventLog {
        private val entries = mutableListOf<LogEntry>()
        private val latestOrder = LinkedHashSet<AggregateRef>()

        override suspend fun append(stream: EventStreamRecord, transport: ByteArray?): AppendOutcome {
            val position = LogPosition(0, entries.size + 1L)
            entries += LogEntry(position, stream, transport)
            latestOrder.remove(stream.ref)
            latestOrder.add(stream.ref)
            return AppendOutcome.Committed(position)
        }

        override fun read(ref: AggregateRef, fromVersion: Int, toVersion: Int): Flow<EventStreamRecord> = emptyFlow()

        override suspend fun readKeyChanges(ref: AggregateRef, fromVersion: Int): List<KeyChanges> = emptyList()

        override suspend fun readTail(ref: AggregateRef, fromVersion: Int, earlier: Int): AggregateTail {
            require(fromVersion >= 1) { "A stream has a version from 1." }
            require(earlier >= 0) { "At most a non-negative number of earlier requests." }
            return AggregateTail.of(emptyList(), emptyList())
        }

        override fun readEntries(ref: AggregateRef, fromVersion: Int, toVersion: Int): Flow<LogEntry> = emptyFlow()

        override suspend fun positionOf(ref: AggregateRef, version: Int): LogPosition? = null

        override suspend fun findByRequestId(
            type: AggregateType,
            tenantId: String,
            requestId: String,
        ): RequestLookup? = null

        override suspend fun claimCreation(
            type: AggregateType,
            tenantId: String,
            requestId: String,
            claim: CreationClaim,
        ): CreationClaim = claim

        override suspend fun hasCreationClaims(type: AggregateType): Boolean = false

        override suspend fun voidRequest(ref: AggregateRef, requestId: String, sourceAppendId: String?): RequestLookup = RequestLookup.Voided.of(
            null
        )

        override fun sharesRequestKey(one: AggregateRef, other: AggregateRef): Boolean =
            one.type == other.type && one.tenantId == other.tenantId

        override fun tail(partition: Int, after: Long?): Flow<LogEntry> = entries.asFlow()

        override suspend fun head(partition: Int): Long? = entries.lastOrNull()?.position?.sequence

        override suspend fun frontier(partition: Int): Long = head(partition) ?: 0L

        override suspend fun appendedElsewhere(cursors: Map<Int, Long>): Set<Int> = emptySet()

        override suspend fun handedOff(partition: Int) = Unit

        override val accessWalks: AccessWalks = object : AccessWalks {
            override suspend fun stamp(stamp: AccessStamp): Int = 0

            override suspend fun holds(type: AggregateType): Boolean = entries.any { it.stream.ref.type == type }

            override suspend fun aggregates(type: AggregateType, after: String?, limit: Int): AggregatePage =
                pageAggregates(type, after, limit)

            override suspend fun walk(type: AggregateType): AccessWalk? = null

            override suspend fun replace(type: AggregateType, before: AccessWalk?, after: AccessWalk): Boolean = false

            override fun serve(schemas: Map<AggregateType, String>) = Unit

            override suspend fun <T> afterClaim(type: AggregateType, block: suspend (ClaimedLog) -> T): T =
                block(ClaimedLog.of(this@FakeWalkLog, this, type, null))
        }

        private fun pageAggregates(type: AggregateType, after: String?, limit: Int): AggregatePage {
            val refs = entries.map { it.stream.ref }.filter { it.type == type }.distinct()
            if (refs.isEmpty()) return AggregatePage(emptyList(), null)
            return when (mode) {
                Mode.ID_TENANT -> pageKeyed(byIdThenTenant(refs), after, limit)
                Mode.TENANT_ID -> pageKeyed(refs.sortedWith(compareBy({ it.tenantId }, { it.id })), after, limit)
                Mode.PARTITION_ID_TENANT -> pagePartitioned(refs, after, limit)
                Mode.REVERSED -> pageKeyed(refs.sortedBy(AggregatePage::cursorOf).reversed(), after, limit)
                Mode.UNSTABLE_LIMIT -> pageUnstable(refs, after, limit)
                Mode.SKIPPING_RESUME -> pageSkippingResume(refs, after, limit)
                Mode.APPEND_REORDERS -> pageAppendReorders(type, refs, after, limit)
                Mode.NON_TERMINATING -> pageNonTerminating(refs, limit)
            }
        }

        private fun byIdThenTenant(refs: List<AggregateRef>): List<AggregateRef> =
            refs.sortedWith(compareBy({ it.id }, { it.tenantId }))

        private fun pageUnstable(refs: List<AggregateRef>, after: String?, limit: Int): AggregatePage {
            val ordered = byIdThenTenant(refs)
            return pageKeyed(if (limit == 3) ordered.reversed() else ordered, after, limit)
        }

        private fun pageSkippingResume(refs: List<AggregateRef>, after: String?, limit: Int): AggregatePage {
            val ordered = byIdThenTenant(refs)
            val rested = after?.let { cursor ->
                ordered.dropWhile { AggregatePage.cursorOf(it) != cursor }.drop(1)
            } ?: ordered
            val slice = if (after != null && limit == 2) rested.drop(1).take(limit) else rested.take(limit)
            return AggregatePage.of(slice, limit)
        }

        private fun pageAppendReorders(
            type: AggregateType,
            refs: List<AggregateRef>,
            after: String?,
            limit: Int,
        ): AggregatePage {
            val ordered = if (entries.any { it.stream.ref.type == type && it.stream.version == 3 }) {
                latestOrder.filter { it.type == type }
            } else {
                byIdThenTenant(refs)
            }
            return pageKeyed(ordered, after, limit)
        }

        private fun pageNonTerminating(refs: List<AggregateRef>, limit: Int): AggregatePage {
            val ordered = byIdThenTenant(refs)
            return if (limit > refs.size) AggregatePage(ordered, null) else AggregatePage(ordered.take(limit), "loop")
        }

        private fun pageKeyed(ordered: List<AggregateRef>, after: String?, limit: Int): AggregatePage {
            val rested = after?.let { cursor ->
                ordered.dropWhile { AggregatePage.cursorOf(it) != cursor }.drop(1)
            } ?: ordered
            return AggregatePage.of(rested.take(limit), limit)
        }

        private fun pagePartitioned(refs: List<AggregateRef>, after: String?, limit: Int): AggregatePage {
            val ordered = refs.sortedWith(
                compareBy({ Partitioner.partitionOf(it, partitions) }, { it.id }, { it.tenantId }),
            )
            fun cursor(ref: AggregateRef): String =
                "${Partitioner.partitionOf(ref, partitions)}|${AggregatePage.cursorOf(ref)}"
            val rested = after?.let { current -> ordered.dropWhile { cursor(it) != current }.drop(1) } ?: ordered
            val page = rested.take(limit)
            return AggregatePage(page, page.takeIf { it.size >= limit }?.last()?.let(::cursor))
        }
    }

    private fun spec(mode: Mode): EventLogSpec = object : HooklessLogSpec() {
        override fun createLog(context: String, partitions: Int): EventLog = FakeWalkLog(partitions, mode)
    }

    @Test
    fun `the paged-aggregates case passes compliant logs across key orders (#9111)`() {
        listOf(Mode.ID_TENANT, Mode.TENANT_ID, Mode.PARTITION_ID_TENANT).forEach { mode ->
            spec(mode).`a type's aggregates are paged once each, in the log's order, whatever their tenants`()
        }
    }

    @Test
    fun `the paged-aggregates case rejects reversed, unstable, skipping, reordering, and looping logs (#9111)`() {
        listOf(
            Mode.REVERSED,
            Mode.UNSTABLE_LIMIT,
            Mode.SKIPPING_RESUME,
            Mode.APPEND_REORDERS,
            Mode.NON_TERMINATING,
        ).forEach { mode ->
            assertThrows<AssertionError> {
                spec(mode).`a type's aggregates are paged once each, in the log's order, whatever their tenants`()
            }
        }
    }

    @Test
    fun `access-walk TCK cases skip cleanly when an EventLog exposes null accessWalks`() {
        val noWalks = object : HooklessLogSpec() {
            override fun createLog(context: String, partitions: Int): EventLog =
                object : EventLog by FakeWalkLog(partitions, Mode.ID_TENANT) {
                    override val accessWalks: AccessWalks? get() = null
                }
        }
        val cases = listOf<() -> Unit>(
            noWalks::`a stamp writes the attributes over its range but the streams stamped later, however often it runs`,
            noWalks::`of two stamps of one version, the later claim's stays`,
            noWalks::`a page's stamps are written together, each under its own guard, the later of two that overlap kept`,
            noWalks::`a type's aggregates are paged once each, in the log's order, whatever their tenants`,
            noWalks::`an aggregate whose first append conflicted is none of its type's aggregates`,
            noWalks::`a type the log holds no history of has no walk and claims none, and its first append creates its store`,
            noWalks::`a log told its node's schema records the walk completed as it creates a type's store, an existing one kept`,
            noWalks::`a walk is replaced atomically across all fields, once among concurrent first claims`,
            noWalks::`replace refuses any stale field of the expected walk`,
        )
        cases.forEach { run -> assertThrows<TestAbortedException>(run) }
    }
}
