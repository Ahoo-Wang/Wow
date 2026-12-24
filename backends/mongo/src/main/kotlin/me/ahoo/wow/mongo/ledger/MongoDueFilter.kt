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

package me.ahoo.wow.mongo.ledger

import com.mongodb.client.model.Filters
import me.ahoo.wow.api.aggregate.AggregateRef
import me.ahoo.wow.mongo.ledger.MongoFailureLedger.Companion.AGGREGATE_ID
import me.ahoo.wow.mongo.ledger.MongoFailureLedger.Companion.AGGREGATE_NAME
import me.ahoo.wow.mongo.ledger.MongoFailureLedger.Companion.CONTEXT
import me.ahoo.wow.mongo.ledger.MongoFailureLedger.Companion.DUE_INDEX
import me.ahoo.wow.mongo.ledger.MongoFailureLedger.Companion.NEXT_ATTEMPT_AT
import me.ahoo.wow.mongo.ledger.MongoFailureLedger.Companion.PARTITION
import me.ahoo.wow.mongo.ledger.MongoFailureLedger.Companion.TENANT_ID
import me.ahoo.wow.spi.ledger.DueCursor
import me.ahoo.wow.spi.ledger.ParkedAggregate
import org.bson.conversions.Bson

/**
 * Prefix filter over [DUE_INDEX] for the due entries of a subscription ([prefix]: its service, context and name) in
 * [sorted] partitions up to [now] after [after]; `null` when no partition in [sorted] can hold an entry after [after].
 * When [now] is [ParkedAggregate.NEVER] and [after] is null, every `next_attempt_at` matches so the filter collapses to
 * a single tight prefix equality/in scan with no `$or`; otherwise every `$or` branch is a tight prefix equality + range
 * scan on [DUE_INDEX], so MongoDB merges them in the index's order with no blocking sort.
 */
internal fun dueFilter(
    prefix: List<Bson>,
    sorted: List<Int>,
    now: Long,
    after: DueCursor?,
): Bson? {
    val branches = if (after == null) {
        fullPartitionBranches(prefix, sorted, now)
    } else {
        samePartitionBranches(prefix, sorted, now, after) +
            fullPartitionBranches(prefix, sorted.filter { it > after.partition }, now)
    }
    return when (branches.size) {
        0 -> null
        1 -> branches.single()
        else -> Filters.or(branches)
    }
}

private fun fullPartitionBranches(prefix: List<Bson>, partitions: List<Int>, now: Long): List<Bson> {
    if (partitions.isEmpty()) {
        return emptyList()
    }
    val inParts = if (partitions.size == 1) {
        Filters.eq(PARTITION, partitions.single())
    } else {
        Filters.`in`(PARTITION, partitions)
    }
    if (now == ParkedAggregate.NEVER) {
        return listOf(Filters.and(prefix + inParts))
    }
    return listOf(
        Filters.and(prefix + listOf(inParts, Filters.eq(NEXT_ATTEMPT_AT, null))),
        Filters.and(prefix + listOf(inParts, Filters.lte(NEXT_ATTEMPT_AT, now))),
    )
}

private fun samePartitionBranches(
    prefix: List<Bson>,
    sorted: List<Int>,
    now: Long,
    after: DueCursor,
): List<Bson> {
    val at = after.nextAttemptAt
    if (after.partition !in sorted || at != null && at > now) {
        return emptyList()
    }
    val inSame = prefix + Filters.eq(PARTITION, after.partition)
    if (at == null) {
        val unscheduled = inSame + Filters.eq(NEXT_ATTEMPT_AT, null)
        return afterBranches(after.ref).map { Filters.and(unscheduled + it) } +
            Filters.and(inSame + Filters.lte(NEXT_ATTEMPT_AT, now))
    }
    val atTime = inSame + Filters.eq(NEXT_ATTEMPT_AT, at)
    val afterRef = afterBranches(after.ref).map { Filters.and(atTime + it) }
    return if (at < now) {
        val later = if (now == ParkedAggregate.NEVER) {
            listOf(Filters.gt(NEXT_ATTEMPT_AT, at))
        } else {
            listOf(Filters.gt(NEXT_ATTEMPT_AT, at), Filters.lte(NEXT_ATTEMPT_AT, now))
        }
        afterRef + Filters.and(inSame + later)
    } else {
        afterRef
    }
}

/** The four disjoint prefix-equality + strict-greater branches of `(context, aggregate, tenant, id) > ref`. */
internal fun afterBranches(ref: AggregateRef): List<Bson> {
    val key = listOf(
        CONTEXT to ref.type.context,
        AGGREGATE_NAME to ref.type.name,
        TENANT_ID to ref.tenantId,
        AGGREGATE_ID to ref.id,
    )
    return key.indices.map { index ->
        val (field, value) = key[index]
        Filters.and(key.take(index).map { (equal, same) -> Filters.eq(equal, same) } + Filters.gt(field, value))
    }
}
