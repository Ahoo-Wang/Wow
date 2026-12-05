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

import kotlin.coroutines.cancellation.CancellationException

/*
 * What one instance that a run cannot read, rebuild or write does to the run (#7876), the one rule of every command.
 * The instance is never counted as done, and never ends a run without its name:
 *
 * - A command that copies histories in order stops at it: `import` (its streams, then its keys and executions),
 *   `tail` and `export` print it as `FAILED` with the reason and exit 1, their checkpoints before it, so that the next
 *   run starts at it. A later stream cannot be appended over a missing one. The check before the import,
 *   `import --dry-run` and `check --decode` list in one pass every stream that does not convert or read.
 * - A command that judges or derives instances one by one goes on past it: `check --decode`, `compare` and `snapshot`
 *   print it as `FAILED` with the reason ([orFailed]) and count it apart, never as compared or written; `compare` and
 *   `snapshot` record it in their checkpoints ([recording]), and their next run takes it first. The command exits 1
 *   once every aggregate is done.
 *
 * A store or the network unavailable is not the instance's ([retryable]): it ends the run, which the next one resumes.
 */

/**
 * What [block] gives for one instance; null when it gives none, having reported why, or when it fails. A failure is
 * [report]ed as `FAILED`, [subject] and its reason ([reasonOf]). A cancellation, and a store or the network unavailable
 * ([retryable]), are not the instance's: they end the run.
 */
internal suspend fun <T : Any> orFailed(
    subject: () -> String,
    report: (String) -> Unit,
    block: suspend () -> T?,
): T? = try {
    block()
} catch (cancelled: CancellationException) {
    throw cancelled
} catch (@Suppress("TooGenericExceptionCaught") failure: RuntimeException) {
    if (retryable(failure)) {
        throw failure
    }
    report("FAILED ${subject()}: ${reasonOf(failure)}")
    null
}

/**
 * These recorded instances and [failed], the next run's to take first; null once they are more than
 * [StateComparison.MAX_RECORDED] or were already past it, too many to record, and the next run then walks every
 * instance again.
 */
internal fun <T> List<T>?.recording(failed: Collection<T>): List<T>? =
    this?.plus(failed)?.takeIf { it.size <= StateComparison.MAX_RECORDED }
