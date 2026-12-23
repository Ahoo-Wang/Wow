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

package me.ahoo.wow.migrate

import me.ahoo.wow.spi.StorageRefusedException
import kotlin.coroutines.cancellation.CancellationException

/*
 * What one instance that a run cannot read, rebuild or write does to the run (#7876), the one rule of every command.
 * The instance is never counted as done, and never ends a run without its name:
 *
 * - A command that copies histories in order stops at it: `import` (its streams, then its keys and executions),
 *   `tail` and `export` print it as `FAILED` with the reason and exit 1, their checkpoints before it, so that the next
 *   run starts at it. A later stream cannot be appended over a missing one. `check --decode`, and into PostgreSQL
 *   `check` and the check before the import, list in one pass every stream that does not convert or read.
 * - A command that judges or derives instances one by one goes on past it: `check --decode`, `compare` and `snapshot`
 *   print it as `FAILED` with the reason ([orFailed]) and count it apart, never as compared or written; `compare` and
 *   `snapshot` record it in their checkpoints ([recording]), and their next run takes it first. The command exits 1
 *   once every aggregate is done.
 *
 * Whose a failure is, is said by where it is thrown, positively ([instance], [record]): the instance's own work (its
 * replay, the comparison of its two states), whatever fails; a call of the V10 log or snapshot store, only the store's
 * refusal of the record ([StorageRefusedException], the one failure of a record the SPI defines); the 9.x read, a
 * [MigrationException] (the snapshot that does not read). Any other failure is the run's, a store unavailable
 * ([retryable]) as much as a lost permission or a closed client, checked or not: it ends the run as it is, its stack
 * trace and its exit code included, once the instance it was on is named; the next run takes that instance again.
 */

/**
 * What [block] gives for one instance; null when it gives none, having reported why, or when the instance fails. The
 * instance's failure ([InstanceFailure]) is [report]ed as `FAILED`, [subject] and its reason ([reasonOf]). A
 * cancellation ends the run as it is. Any other failure is the run's: [report]ed as `FAILED the run stopped at`
 * [subject], then thrown as it is, so the run ends with its stack trace and its exit code ([retryable]).
 */
internal suspend fun <T : Any> orFailed(
    subject: () -> String,
    report: (String) -> Unit,
    block: suspend () -> T?,
): T? = try {
    block()
} catch (failure: InstanceFailure) {
    report("FAILED ${subject()}: ${reasonOf(failure.cause)}")
    null
} catch (cancelled: CancellationException) {
    throw cancelled
} catch (@Suppress("TooGenericExceptionCaught") failure: Exception) {
    report("FAILED the run stopped at ${subject()}, a failure not of the instance: ${reasonOf(failure)}")
    throw failure
}

/** A failure that is one instance's, by where it was thrown ([instance], [record]): [orFailed] reports it. */
internal class InstanceFailure(override val cause: Throwable) : RuntimeException(cause.message, cause)

/**
 * [block], an instance's own work: the V10 ref of its 9.x id, its replay, the snapshot of its state, or the comparison
 * of its two states. Whatever fails in it is its, a checked exception as much as any other.
 */
internal suspend fun <T> instance(block: suspend () -> T): T = try {
    block()
} catch (cancelled: CancellationException) {
    throw cancelled
} catch (@Suppress("TooGenericExceptionCaught") failure: Exception) {
    throw InstanceFailure(failure)
}

/**
 * [block], a call of the V10 log or snapshot store for one instance's record. Only the store's refusal of the record
 * ([StorageRefusedException]) is the instance's; any other failure of the store is the run's.
 */
internal suspend fun <T> record(block: suspend () -> T): T = try {
    block()
} catch (refused: StorageRefusedException) {
    throw InstanceFailure(refused)
}

/**
 * These recorded instances and [failed], the next run's to take first; null once they are more than
 * [StateComparison.MAX_RECORDED] or were already past it, too many to record, and the next run then walks every
 * instance again.
 */
internal fun <T> List<T>?.recording(failed: Collection<T>): List<T>? =
    this?.plus(failed)?.takeIf { it.size <= StateComparison.MAX_RECORDED }
