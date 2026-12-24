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

package me.ahoo.wow.runtime.admission

import me.ahoo.wow.api.aggregate.AggregateRef
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.result.Violation
import me.ahoo.wow.spi.StorageUnavailableException
import me.ahoo.wow.spi.log.CreationClaim
import me.ahoo.wow.spi.log.EventLog
import me.ahoo.wow.spi.log.RequestLookup
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger

/**
 * [log] as admission reads it, while the kernel reads [log] itself: each lookup of a request id and each claim of a
 * creation is recorded, by request id, and a lookup fails as a store that is down does while [unavailable].
 */
internal class AdmissionReads(private val log: EventLog) : EventLog by log {
    /** The request ids looked up in the partition of the aggregate a command goes to. */
    val inPartition: MutableList<String> = CopyOnWriteArrayList()

    /** The request ids looked up across an aggregate type. */
    val acrossType: MutableList<String> = CopyOnWriteArrayList()

    /** The aggregate types looked up whole, one for each of [acrossType]. */
    val types: MutableList<AggregateType> = CopyOnWriteArrayList()
    val claims: MutableList<String> = CopyOnWriteArrayList()

    @Volatile
    var unavailable = false

    /** Every request id looked up, whatever the lookup spans. */
    val lookups: List<String> get() = inPartition + acrossType

    override suspend fun findByRequestId(ref: AggregateRef, requestId: String): RequestLookup? {
        inPartition += requestId
        ensureAvailable()
        return log.findByRequestId(ref, requestId)
    }

    override suspend fun findByRequestId(type: AggregateType, tenantId: String, requestId: String): RequestLookup? {
        acrossType += requestId
        types += type
        ensureAvailable()
        return log.findByRequestId(type, tenantId, requestId)
    }

    override suspend fun claimCreation(
        type: AggregateType,
        tenantId: String,
        requestId: String,
        claim: CreationClaim,
    ): CreationClaim {
        claims += requestId
        return log.claimCreation(type, tenantId, requestId, claim)
    }

    private fun ensureAvailable() {
        if (unavailable) throw StorageUnavailableException("The log is unavailable; retry later.")
    }
}

/**
 * A rule that a command stops meeting (#10852): it takes the first [taken] checks of a [body] sent to an aggregate and
 * refuses every later one, as a rule of the time does (`@Future`), or one a release tightened.
 */
internal class RefusingLater(private val body: Class<*>, private val taken: Int = 1) : CommandValidator {
    private val checks = ConcurrentHashMap<AggregateRef, AtomicInteger>()

    override fun validate(command: CommandCandidate): List<Violation> {
        if (!body.isInstance(command.body)) {
            return emptyList()
        }
        val check = checks.computeIfAbsent(command.ref) { AtomicInteger() }.incrementAndGet()
        return if (check <= taken) emptyList() else listOf(VIOLATION)
    }

    companion object {
        val VIOLATION: Violation = Violation.of("until", "Future", "It must be a time to come.")
    }
}
