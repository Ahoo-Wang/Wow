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

package me.ahoo.wow.spi.ledger

import me.ahoo.wow.api.annotation.InternalWowApi

/*
 * The transitions of what an entry keeps besides its parking, or after it ended (ParkedAggregate.parked): what was
 * skipped, and what is awaited. As those of ParkedTransitions.kt, each is pure and gives the entry its next revision.
 * One that may leave nothing to keep returns null then, and the entry is deleted.
 *
 * An entry that parks nothing has a next attempt exactly while it awaits receipts: when it stops waiting for them.
 */

/**
 * What this entry skipped, as far as it counts for a parking at [entry]'s place: null once the partition or the topic's
 * incarnation is another, where the range names other entries.
 */
internal fun ParkedAggregate.skippedAt(entry: ParkedAggregate): SkippedRange? =
    skipped.takeIf { partition == entry.partition && fromIncarnation == entry.fromIncarnation }

/**
 * [entry]'s parking in the place of this entry, which parks nothing: as [entry] would be inserted, with its own retry
 * state, but failed later than the parking that ended, and still passing over what was skipped here or there. What is
 * awaited here stays awaited, so a rejection that comes later still finds the retries its execution spent.
 */
@InternalWowApi
fun ParkedAggregate.takenOverWith(entry: ParkedAggregate): ParkedAggregate {
    require(!parked) { "Only an entry that parks nothing is taken over, not the parking $parkingId." }
    return entry.copyWith(
        failedAt = maxOf(entry.failedAt, failedAt + 1),
        skipped = entry.skipped?.mergedWith(skippedAt(entry)) ?: skippedAt(entry),
        awaited = awaited ?: entry.awaited,
        revision = revision + 1,
    )
}

/** This entry with what [entry] skipped and awaits besides its own, or null when that adds nothing. */
internal fun ParkedAggregate.withRemainsOf(entry: ParkedAggregate): ParkedAggregate? {
    val merged = entry.skippedAt(this)?.mergedWith(skipped) ?: skipped
    val takesAwaited = awaited == null && entry.awaited != null
    if (merged == skipped && !takesAwaited) {
        return null
    }
    return copyWith(
        skipped = merged,
        awaited = awaited ?: entry.awaited,
        nextAttemptAt = if (!parked && takesAwaited) entry.nextAttemptAt else nextAttemptAt,
        revision = revision + 1,
    )
}

/**
 * This entry with its parking ended by an operator's skip of [range], which joins what was skipped before: it parks
 * nothing, drops the request, and awaits nothing, since nothing of the aggregate is retried from here any more.
 */
@InternalWowApi
fun ParkedAggregate.skippedTo(range: SkippedRange): ParkedAggregate = copyWith(
    parked = false,
    skipped = range.mergedWith(skipped),
    awaited = null,
    request = null,
    unknownRequest = null,
    nextAttemptAt = null,
    revision = revision + 1,
)

/**
 * This entry awaiting the receipts of [commands] too, which a retry of the execution at [version] is about to send,
 * [retries] automatic retries made; null when it awaits them already. Those of another execution are awaited no more:
 * an entry awaits one execution's, the latest retried. The last receipt answered is kept either way.
 */
@InternalWowApi
fun ParkedAggregate.awaiting(
    version: Int,
    retries: Int,
    automatic: Boolean,
    commands: Set<String>,
): ParkedAggregate? {
    require(commands.isNotEmpty()) { "A retry that sends no command awaits no receipt." }
    val same = awaited?.takeIf { it.version == version }
    val next = AwaitedReceipts(
        version = version,
        retries = retries,
        automatic = automatic,
        commands = same?.commands.orEmpty() + commands,
        receipt = awaited?.receipt,
    )
    return if (next == awaited) null else copyWith(awaited = next, revision = revision + 1)
}

/**
 * This entry with its parking ended by a retry that handled everything it held back: null when nothing remains, else
 * what does. While it awaits receipts it does so until [expiresAt]; the last receipt answered is not kept for its own
 * sake.
 */
@InternalWowApi
fun ParkedAggregate.handedOver(expiresAt: Long): ParkedAggregate? {
    val pending = awaited?.takeIf { it.commands.isNotEmpty() }
    if (pending == null && skipped == null) {
        return null
    }
    return copyWith(
        parked = false,
        awaited = pending,
        request = null,
        unknownRequest = null,
        nextAttemptAt = expiresAt.takeIf { pending != null },
        revision = revision + 1,
    )
}

/**
 * This entry once the receipt of [commandId] came and asks nothing more of it. Null when nothing remains: it parked
 * nothing, and awaited that receipt alone.
 */
@InternalWowApi
fun ParkedAggregate.settled(commandId: String): ParkedAggregate? {
    val pending = awaited?.commands.orEmpty() - commandId
    if (pending.isEmpty() && !parked) {
        return withoutAwaited()
    }
    val left = awaited?.takeIf { pending.isNotEmpty() || it.receipt != null }?.copyWith(commands = pending)
    return copyWith(awaited = left, revision = revision + 1)
}

/** This entry with nothing skipped; null when nothing remains. */
@InternalWowApi
fun ParkedAggregate.withoutSkipped(): ParkedAggregate? =
    if (parked || awaited != null) copyWith(skipped = null, revision = revision + 1) else null

/** This entry awaiting nothing; null when nothing remains. */
@InternalWowApi
fun ParkedAggregate.withoutAwaited(): ParkedAggregate? = when {
    parked -> copyWith(awaited = null, revision = revision + 1)
    skipped != null -> copyWith(awaited = null, nextAttemptAt = null, revision = revision + 1)
    else -> null
}

/**
 * This entry once a command its aggregate's execution at [entry]'s version sent to another context was rejected, the
 * receipt read at [receipt] (null when that is not known); null when it changes nothing: a copy of a receipt answered,
 * [entry]'s own parking, or a parking that can only be skipped, which no retry runs from.
 *
 * - An entry that parks nothing is taken over by [entry] ([takenOverWith]). When it awaited this very execution,
 *   [entry] has the retries that execution spent, and what an operator set for them: its budget goes on.
 * - A parking from a later version is replaced by [entry], as any earlier failure replaces it ([placedAs]).
 * - A parking from the same version or an earlier one is parked anew in its place, by [entry]'s `parkingId`, so a retry
 *   that runs from it, on whichever node, does not end it.
 *
 * Whichever it is, the entry remembers [receipt] ([answering]), by which a copy is told, and so is the writer's own try
 * whose answer was lost.
 */
@InternalWowApi
fun ParkedAggregate.rejectedAt(entry: ParkedAggregate, receipt: ReceiptMark?): ParkedAggregate? {
    if (receipt != null && awaited?.receipt?.covers(receipt) == true) {
        return null
    }
    val placed = when {
        !parked -> {
            val same = awaited?.version == entry.fromVersion
            takenOverWith(if (same) entry.keepingSettingsOf(this) else entry)
        }
        entry.parkingId == parkingId -> return null
        entry.fromVersion < fromVersion -> placedAs(entry)
        skipOnly -> return null
        else -> placedAs(parkedAnew(entry))
    }
    return placed.withRetriesOf(awaited).answering(entry.fromVersion, awaited, receipt)
}

/** This entry inserted by a rejection read at [receipt], if that is known, which a copy is told by. */
@InternalWowApi
fun ParkedAggregate.asRejected(receipt: ReceiptMark?): ParkedAggregate =
    copyWith(revision = 0).answering(fromVersion, awaited, receipt)

/** This parking made anew by [entry]'s failure at its version or a later one, which is its reason only at its own. */
private fun ParkedAggregate.parkedAnew(entry: ParkedAggregate): ParkedAggregate = copyWith(
    parkingId = entry.parkingId,
    reason = if (entry.fromVersion == fromVersion) entry.reason else reason,
    failedAt = entry.failedAt,
)

/** This entry with at least the retries its execution spent as [awaited] says, the last of them ending as it failed. */
private fun ParkedAggregate.withRetriesOf(awaited: AwaitedReceipts?): ParkedAggregate =
    if (awaited == null || awaited.version != fromVersion || awaited.retries <= retries) {
        this
    } else {
        copyWith(retries = awaited.retries, lastRetryAt = failedAt)
    }

/**
 * This entry, just parked, once the rejection at [receipt] of the execution at [version] was answered, where [held] was
 * awaited before. The execution's other commands are awaited no more: its next retry sends them all again. Another
 * execution's still are, so its retries are not lost with this one.
 */
private fun ParkedAggregate.answering(
    version: Int,
    held: AwaitedReceipts?,
    receipt: ReceiptMark?,
): ParkedAggregate {
    val mark = receipt ?: held?.receipt
    val next = when {
        held != null && held.version != version -> held.copyWith(receipt = mark)
        mark == null -> null
        else -> AwaitedReceipts(
            version = version,
            retries = if (fromVersion == version) retries else held?.retries ?: 0,
            automatic = held?.automatic == true,
            commands = emptySet(),
            receipt = mark,
        )
    }
    return copyWith(awaited = next)
}
