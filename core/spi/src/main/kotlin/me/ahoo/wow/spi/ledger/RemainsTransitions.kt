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
import me.ahoo.wow.api.ledger.Recoverable

/*
 * The transitions of what an entry keeps besides its parking, or after it ended (ParkedAggregate.parked): what was
 * skipped, and what is awaited. As those of ParkedTransitions.kt, each is pure and gives the entry its next revision.
 * One that may leave nothing to keep returns null then, and the entry is deleted.
 *
 * An entry that parks nothing has a next attempt while a receipt may still come: when it stops waiting for those it
 * awaits, and until when it keeps what was skipped though the checkpoint has passed it. A rejection that comes by then
 * may park the aggregate below what was skipped, and its retry must still pass over that.
 */

/**
 * What this entry skipped, as far as it counts for a parking at [entry]'s place: null once the partition or the topic's
 * incarnation is another, where the range names other entries.
 */
internal fun ParkedAggregate.skippedAt(entry: ParkedAggregate): SkippedRange? =
    skipped.takeIf { isPlacedAs(entry) }

/** How far this entry held back, as far as it counts for a parking at [entry]'s place ([skippedAt]). */
internal fun ParkedAggregate.heldAt(entry: ParkedAggregate): Long? = heldThrough.takeIf { isPlacedAs(entry) }

/** Whether a sequence of this entry's names the same source entry at [entry]'s place. */
private fun ParkedAggregate.isPlacedAs(entry: ParkedAggregate): Boolean =
    partition == entry.partition && fromIncarnation == entry.fromIncarnation

/** The later of two sequences or times, either of which may be missing. */
internal fun furthest(one: Long?, other: Long?): Long? =
    if (one == null || other == null) one ?: other else maxOf(one, other)

/**
 * What is awaited once this entry and [entry] are one at [place]: the commands of this one's execution, or those of
 * [entry]'s when it awaits none; the last receipt answered; and the versions either skipped, as far as the range they
 * were skipped with counts there ([skippedAt]). Null when nothing is.
 */
internal fun ParkedAggregate.awaitedWith(entry: ParkedAggregate, place: ParkedAggregate): AwaitedReceipts? {
    val both = listOfNotNull(awaited, entry.awaited)
    val kept = both.firstOrNull { it.commands.isNotEmpty() } ?: both.firstOrNull() ?: return null
    val receipt = awaited?.receipt ?: kept.receipt
    val versions = skippedVersionsAt(place) + entry.skippedVersionsAt(place)
    val covered = if (place.parked) {
        (coveredVersionsAt(place) + entry.coveredVersionsAt(place)).filterTo(LinkedHashSet()) { it > place.fromVersion }
    } else {
        emptySet()
    }
    if (isEmpty(kept.commands, receipt, versions, covered)) return null
    return kept.copyWith(receipt = receipt, skippedVersions = versions, coveredVersions = covered)
}

private fun isEmpty(commands: Set<String>, receipt: ReceiptMark?, skipped: Set<Int>, covered: Set<Int>): Boolean {
    if (receipt != null) return false
    return commands.isEmpty() && skipped.isEmpty() && covered.isEmpty()
}

/** The versions this entry skipped, as far as they count for a parking at [place] ([skippedAt]). */
private fun ParkedAggregate.skippedVersionsAt(place: ParkedAggregate): Set<Int> =
    awaited?.skippedVersions?.takeIf { isPlacedAs(place) }.orEmpty()

/** The displaced parked versions this entry covers at [place] ([skippedAt]). */
private fun ParkedAggregate.coveredVersionsAt(place: ParkedAggregate): Set<Int> =
    awaited?.coveredVersions?.takeIf { isPlacedAs(place) }.orEmpty()

/** [awaited] once this parking moves to [entry]'s place: drops covered versions at or below [entry]'s version, or of another place. */
internal fun ParkedAggregate.awaitedPlacedAs(entry: ParkedAggregate): AwaitedReceipts? {
    val held = awaited ?: return null
    if (held.coveredVersions.isEmpty()) return held
    val kept = if (isPlacedAs(entry)) {
        held.coveredVersions.filterTo(LinkedHashSet()) { it > entry.fromVersion }
    } else {
        emptySet()
    }
    if (kept == held.coveredVersions) return held
    return if (isEmpty(held.commands, held.receipt, held.skippedVersions, kept)) {
        null
    } else {
        held.copyWith(coveredVersions = kept)
    }
}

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
        awaited = awaitedWith(entry, place = entry),
        revision = revision + 1,
    )
}

/** This entry with what [entry] skipped, awaits and held back besides its own, or null when that adds nothing. */
internal fun ParkedAggregate.withRemainsOf(entry: ParkedAggregate): ParkedAggregate? {
    val merged = entry.skippedAt(this)?.mergedWith(skipped) ?: skipped
    val awaits = awaitedWith(entry, place = this)
    val held = furthest(heldThrough, entry.heldAt(this))
    if (merged == skipped && awaits == awaited && held == heldThrough) {
        return null
    }
    return copyWith(
        skipped = merged,
        awaited = awaits,
        heldThrough = held,
        nextAttemptAt = if (parked) nextAttemptAt else furthest(nextAttemptAt, entry.nextAttemptAt),
        revision = revision + 1,
    )
}

/**
 * This entry with its parking ended by an operator's skip of [range], which joins what was skipped before: it parks
 * nothing, holds nothing back, and drops the request and what an operator set for the retries of that parking.
 *
 * [expiresAt] is until when a receipt may still park the aggregate, null for a subscription no receipt does: what was
 * skipped is kept until then at least, and with it the version the parking was from, whose commands may still be
 * rejected ([awaitedOnceSkipped]). Nothing is awaited where no receipt parks the aggregate.
 */
@InternalWowApi
fun ParkedAggregate.skippedTo(range: SkippedRange, expiresAt: Long? = null): ParkedAggregate = copyWith(
    parked = false,
    skipped = range.mergedWith(skipped),
    awaited = if (expiresAt == null) null else awaitedOnceSkipped(),
    heldThrough = null,
    request = null,
    unknownRequest = null,
    retrySpec = null,
    recoverable = Recoverable.UNKNOWN,
    unknownRecoverable = null,
    nextAttemptAt = expiresAt,
    revision = revision + 1,
)

/**
 * What is awaited once an operator skipped the parking from [ParkedAggregate.fromVersion], which joins the versions
 * skipped before. The commands of the execution skipped are awaited no more, since it is not retried; those of another
 * execution still are, with the retries it spent. The last receipt answered is kept, by which a copy of it is told.
 */
private fun ParkedAggregate.awaitedOnceSkipped(): AwaitedReceipts {
    val covered = awaited?.coveredVersions.orEmpty()
    val versions = awaited?.skippedVersions.orEmpty() + covered + fromVersion
    val held = awaited ?: return AwaitedReceipts(
        version = fromVersion,
        retries = 0,
        automatic = false,
        commands = emptySet(),
        skippedVersions = versions,
    )
    val commands = if (held.version == fromVersion || held.version in covered) emptySet() else held.commands
    return held.copyWith(commands = commands, skippedVersions = versions, coveredVersions = emptySet())
}

/**
 * What is left of this once none of its commands is awaited and the parking ended: the last receipt answered and the
 * versions skipped, null when there is neither (displaced covered versions go with the parking).
 */
private fun AwaitedReceipts.withoutCommands(): AwaitedReceipts? =
    if (receipt == null && skippedVersions.isEmpty()) {
        null
    } else {
        copyWith(commands = emptySet(), coveredVersions = emptySet())
    }

/**
 * This entry awaiting the receipts of [commands] too, which a retry of the execution at [version] is about to send,
 * [retries] automatic retries made; null when it awaits them already. Those of another execution are awaited no more:
 * an entry awaits one execution's, the latest retried. The last receipt answered, the versions skipped and any covered
 * displaced versions are kept either way.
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
        skippedVersions = awaited?.skippedVersions.orEmpty(),
        coveredVersions = awaited?.coveredVersions.orEmpty(),
    )
    return if (next == awaited) null else copyWith(awaited = next, revision = revision + 1)
}

/**
 * This entry with its parking ended by a retry that handled everything it held back: null when nothing remains, else
 * what does. While it awaits receipts it does so until [expiresAt]; displaced covered versions are cleared since the
 * retry ran past them, and the last receipt answered is kept only beside what was skipped. An
 * [Recoverable.UNRECOVERABLE] mark from the resolved failure is cleared so a subsequent rejection of what the retry
 * sent is still retried automatically. What was skipped is kept until [skippedUntil] at least, as a skip keeps it
 * ([skippedTo]): null for a subscription whose aggregates no receipt parks.
 */
@InternalWowApi
fun ParkedAggregate.handedOver(expiresAt: Long, skippedUntil: Long? = null): ParkedAggregate? {
    val pending = awaited?.takeIf { it.commands.isNotEmpty() }?.copyWith(coveredVersions = emptySet())
    if (pending == null && skipped == null) {
        return null
    }
    return copyWith(
        parked = false,
        awaited = pending ?: awaited?.withoutCommands(),
        heldThrough = null,
        request = null,
        unknownRequest = null,
        recoverable = if (recoverable == Recoverable.UNRECOVERABLE) Recoverable.UNKNOWN else recoverable,
        nextAttemptAt = if (pending != null) expiresAt else skippedUntil,
        revision = revision + 1,
    )
}

/**
 * This entry once the receipt of [commandId] came and asks nothing more of it. Null when nothing remains: it parked and
 * skipped nothing, and awaited that receipt alone. One that keeps what was skipped keeps it as long as before.
 */
@InternalWowApi
fun ParkedAggregate.settled(commandId: String): ParkedAggregate? {
    val pending = awaited?.commands.orEmpty() - commandId
    if (pending.isEmpty() && !parked && skipped == null) {
        return null
    }
    val left = when {
        pending.isNotEmpty() -> awaited?.copyWith(commands = pending)
        parked -> awaited?.takeIf {
            it.receipt != null || it.skippedVersions.isNotEmpty() || it.coveredVersions.isNotEmpty()
        }?.copyWith(commands = emptySet())
        else -> awaited?.withoutCommands()
    }
    return copyWith(awaited = left, revision = revision + 1)
}

/**
 * This entry with nothing skipped, neither the range nor a version; null when nothing remains. The last receipt
 * answered is not kept for its own sake by an entry that parks nothing, as when a retry hands over ([handedOver]).
 */
@InternalWowApi
fun ParkedAggregate.withoutSkipped(): ParkedAggregate? =
    if (parked || awaited?.commands?.isNotEmpty() == true) {
        copyWith(skipped = null, awaited = awaited?.withoutSkippedVersions(), revision = revision + 1)
    } else {
        null
    }

/**
 * This entry awaiting nothing, its time for that over; null when nothing remains. No rejection is expected any more, so
 * the versions skipped go too: a range skipped stays for a restart below it alone.
 */
@InternalWowApi
fun ParkedAggregate.withoutAwaited(): ParkedAggregate? = when {
    parked -> copyWith(awaited = null, revision = revision + 1)
    skipped != null -> copyWith(awaited = null, nextAttemptAt = null, revision = revision + 1)
    else -> null
}

/**
 * This entry once a command its aggregate's execution at [entry]'s version sent to another context was rejected, the
 * receipt read at [receipt] (null when that is not known); null when it changes nothing: a copy of a receipt answered,
 * an execution an operator skipped, [entry]'s own parking, or a parking that can only be skipped, which no retry runs
 * from.
 *
 * An execution was skipped when the parking skipped was from its version, or displaced/absorbed a later version's
 * rejection while that parking stood ([AwaitedReceipts.skippedVersions]). One that merely lies in the range skipped was
 * handled before the parking or between two skips: its rejection parks the aggregate, and its retry passes over the
 * rest of that range.
 *
 * - An entry that parks nothing is taken over by [entry] ([takenOverWith]). When it awaits commands of this very
 *   execution, [entry] has the retries that execution spent, and what an operator set for them: its budget goes on.
 * - A parking from a later version is replaced by [entry], as any earlier failure replaces it ([placedAs]), remembering
 *   the displaced version in [AwaitedReceipts.coveredVersions] so a skip of [entry] discards it too, unless it is not
 *   to be handled any more ([displacedOwed] false): a retry handles what is covered. What this entry covered stays so.
 * - A parking from the same version or an earlier one is parked anew in its place, by [entry]'s `parkingId`, so a retry
 *   that runs from it, on whichever node, does not end it; when [entry] is from a strictly later version in the same
 *   partition and incarnation, [entry]'s version is remembered in [AwaitedReceipts.coveredVersions] as well so both
 *   receipt arrival orders behave identically.
 *
 * Whichever it is, the entry remembers [receipt] ([answering]), by which a copy is told, and so is the writer's own try
 * whose answer was lost.
 */
@InternalWowApi
fun ParkedAggregate.rejectedAt(
    entry: ParkedAggregate,
    receipt: ReceiptMark?,
    displacedOwed: Boolean = true,
): ParkedAggregate? {
    if (receipt != null && awaited?.receipt?.covers(receipt) == true) {
        return null
    }
    if (entry.fromVersion in awaited?.skippedVersions.orEmpty()) {
        return null
    }
    var displaced: Int? = null
    val placed = when {
        !parked -> {
            val same = awaited?.version == entry.fromVersion && awaited.commands.isNotEmpty()
            takenOverWith(if (same) entry.keepingSettingsOf(this) else entry)
        }
        entry.parkingId == parkingId -> return null
        entry.fromVersion < fromVersion -> {
            displaced = fromVersion.takeIf { displacedOwed && isPlacedAs(entry) }
            placedAs(entry)
        }
        skipOnly -> return null
        else -> {
            if (isPlacedAs(entry) && entry.fromVersion > fromVersion) displaced = entry.fromVersion
            placedAs(parkedAnew(entry))
        }
    }
    return placed.withRetriesOf(awaited).answering(entry.fromVersion, awaited, receipt, covered = displaced)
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
 * execution's still are, so its retries are not lost with this one; one that awaits none leaves its place to this one.
 * The versions skipped stay skipped, and any displaced parked version [covered] stays covered while the parking stands.
 */
private fun ParkedAggregate.answering(
    version: Int,
    held: AwaitedReceipts?,
    receipt: ReceiptMark?,
    covered: Int? = null,
): ParkedAggregate {
    val mark = receipt ?: held?.receipt
    val skippedVersions = held?.skippedVersions.orEmpty()
    val coveredVersions = (awaited?.coveredVersions.orEmpty() + listOfNotNull(covered))
        .filterTo(LinkedHashSet()) { it > fromVersion }
    val same = held?.takeIf { it.version == version }
    val next = when {
        held != null && same == null && held.commands.isNotEmpty() ->
            held.copyWith(receipt = mark, coveredVersions = coveredVersions)
        mark == null && skippedVersions.isEmpty() && coveredVersions.isEmpty() -> null
        else -> AwaitedReceipts(
            version = version,
            retries = if (fromVersion == version) retries else same?.retries ?: 0,
            automatic = same?.automatic == true,
            commands = emptySet(),
            receipt = mark,
            skippedVersions = skippedVersions,
            coveredVersions = coveredVersions,
        )
    }
    return copyWith(awaited = next)
}
