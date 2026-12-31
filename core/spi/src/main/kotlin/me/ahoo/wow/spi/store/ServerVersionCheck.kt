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

package me.ahoo.wow.spi.store

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.TimeoutCancellationException
import me.ahoo.wow.api.annotation.InternalWowApi
import me.ahoo.wow.spi.Fatals
import me.ahoo.wow.spi.observation.NodeStepFailed
import me.ahoo.wow.spi.observation.Observer

/**
 * The check of a server's version that a backend makes once at its start, which advises and refuses nothing: a read
 * that fails is told to the node's observer ([NodeStepFailed.Step.SERVER_VERSION], the exception's class alone) and to
 * the backend, which logs it, and the start goes on (#11565). An error fatal to the JVM passes ([Fatals]), and so does
 * the cancellation of the caller.
 *
 * [probe] and [check] are inline, so that one body serves a backend that blocks and one that suspends: the latter's
 * `read` suspends where it is called, within a `withTimeout` where it needs one, and it passes `ensureActive`.
 */
@InternalWowApi
object ServerVersionCheck {
    /** How most servers write their version: `major.minor` at its start, whatever follows (`9.5.0-rc1`). */
    val MAJOR_MINOR: Regex = Regex("^(\\d+)\\.(\\d+)")

    /** The [major] and [minor] numbers of a server's version, which alone tell whether it is supported. */
    @InternalWowApi
    data class Parsed(val major: Int, val minor: Int)

    /**
     * The numbers [raw] begins with, as [pattern] finds them: its first group is the major number, its second the
     * minor, 0 where [pattern] lets it be left out. Null when [raw] names no version [pattern] recognizes.
     */
    fun parse(raw: String?, pattern: Regex = MAJOR_MINOR): Parsed? {
        val (major, minor) = raw?.trim()?.let { pattern.find(it) }?.destructured ?: return null
        return Parsed(
            major = major.toIntOrNull() ?: return null,
            minor = if (minor.isEmpty()) 0 else minor.toIntOrNull() ?: return null,
        )
    }

    /** Whether [version] is [minimum] or later. */
    fun isSupported(version: Parsed, minimum: Parsed): Boolean =
        version.major > minimum.major || (version.major == minimum.major && version.minor >= minimum.minor)

    /**
     * What [read] of the server of [target] answers; null when it failed or ran out of its time, which [onFailure] was
     * told, and only then: a server that names no version answers an empty text. A caller that suspends gives
     * [ensureActive], its own coroutine's, which tells its cancellation from a time that was the read's alone.
     */
    inline fun probe(
        target: String,
        observer: Observer = Observer.NONE,
        ensureActive: () -> Unit = {},
        onFailure: (Exception) -> Unit,
        read: () -> String?,
    ): String? = try {
        read().orEmpty()
    } catch (timedOut: TimeoutCancellationException) {
        // The time that ran out may be the caller's, not the read's: that is its cancellation, and no failed probe.
        ensureActive()
        observer.observed(NodeStepFailed.of(NodeStepFailed.Step.SERVER_VERSION, target, timedOut))
        onFailure(timedOut)
        null
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (@Suppress("TooGenericExceptionCaught") failure: Exception) {
        Fatals.fatalIn(failure)?.let { throw it }
        observer.observed(NodeStepFailed.of(NodeStepFailed.Step.SERVER_VERSION, target, failure))
        onFailure(failure)
        null
    }

    /**
     * The version [subject], a server as its backend names it in a log, answers to [read], when it is below [minimum],
     * the backend's documented one: what the backend warns of. Null when it is not, when it names no version [pattern]
     * recognizes, and when the read failed ([probe]); each is reported through [debug], the backend's own `DEBUG` log.
     */
    inline fun check(
        subject: String,
        target: String,
        observer: Observer,
        minimum: String,
        pattern: Regex = MAJOR_MINOR,
        ensureActive: () -> Unit = {},
        noinline debug: (String, Throwable?) -> Unit,
        read: () -> String?,
    ): String? {
        val raw = probe(
            target = target,
            observer = observer,
            ensureActive = ensureActive,
            onFailure = { failure -> debug("Unable to probe the version of $subject.", failure) },
            read = read,
        ) ?: return null
        return belowMinimum(subject, raw, minimum, pattern, debug)
    }

    /** [raw], the version [subject] answered, trimmed, when [check] is to tell it. */
    @PublishedApi
    internal fun belowMinimum(
        subject: String,
        raw: String,
        minimum: String,
        pattern: Regex,
        debug: (String, Throwable?) -> Unit,
    ): String? {
        val version = parse(raw, pattern)
        if (version == null) {
            debug("Unrecognized version [$raw] of $subject.", null)
            return null
        }
        val required = requireNotNull(parse(minimum, pattern)) { "The minimum version $minimum of $subject is none." }
        val detected = raw.trim()
        if (!isSupported(version, required)) {
            return detected
        }
        debug("$subject reports supported version $detected.", null)
        return null
    }
}
