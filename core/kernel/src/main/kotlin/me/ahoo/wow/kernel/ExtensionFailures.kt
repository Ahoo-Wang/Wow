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

package me.ahoo.wow.kernel

import io.github.oshai.kotlinlogging.KotlinLogging
import me.ahoo.wow.spi.Fatals
import me.ahoo.wow.spi.RepeatedWarnings
import me.ahoo.wow.spi.redacted

/**
 * Consults an application's or a module's extension about a failure (a classifier, a describer: their [kind]), whose
 * own failure is its "no opinion" (#7537): whatever it throws but a fatal error ([Fatals.isFatal]), an [Error] such as
 * a [NotImplementedError] included, is answered as null, and the flow goes on as if it had none. It never fails the
 * entry, the lane or the node it was consulted for.
 *
 * Only the caller's own cancellation passes a guard, and a guard here never meets it: an extension is consulted outside
 * any suspension, so a cancellation it throws is its own (a `withTimeout` inside it), never its caller's, and is no
 * opinion like any other failure. Swallowing it loses nothing: a caller that is cancelled learns so at its next
 * suspension. An [InterruptedException] is its own too, and its interrupt flag is not put back: the thread is a shared
 * dispatcher's, and a flag left on it would fail the next unrelated task there.
 *
 * Its warning names the extension's class, the failure's class and the frame that threw, never a message or a value:
 * the first at once, then at most once a minute for each extension's class ([RepeatedWarnings]), with how many were
 * held back since. Each failure is also logged at DEBUG with its redacted stack trace (class names and frames, never a
 * message), for an operator who turns that logger up.
 */
internal class ExtensionFailures(
    private val kind: String,
    private val warnings: RepeatedWarnings = RepeatedWarnings(),
) {
    /** What [extension] answers by [consult], or null when it throws (its "no opinion"). */
    @Suppress("TooGenericExceptionCaught") // An extension's failure is its no opinion, an Error's too.
    fun <E : Any, T> consulted(extension: E, consult: (E) -> T?): T? = try {
        consult(extension)
    } catch (failure: Throwable) {
        Fatals.fatalIn(failure)?.let { throw it }
        warn(extension, failure)
        null
    }

    private fun warn(extension: Any, failure: Throwable) {
        val type = extension.javaClass
        if (logger.isDebugEnabled()) {
            logger.debug(failure.redacted()) {
                "The $kind ${type.name} failed with ${failure.javaClass.name}; it gives no opinion."
            }
        }
        val held = warnings.due(type) ?: return
        val frame = failure.stackTrace.firstOrNull()?.let { " at $it" }.orEmpty()
        val since = if (held > 0) " ($held more since the last warning)" else ""
        logger.warn {
            "The $kind ${type.name} failed with ${failure.javaClass.name}$frame; it gives no opinion and the failure " +
                "it was asked about goes on without it$since."
        }
    }

    private companion object {
        private val logger = KotlinLogging.logger {}
    }
}
