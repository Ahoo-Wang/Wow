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

package me.ahoo.wow.spi

import me.ahoo.wow.api.annotation.InternalWowApi
import java.util.Collections
import java.util.IdentityHashMap

/**
 * A message-free copy of this throwable: preserves each throwable's class name (as the copy's message) and stack trace,
 * its causes and its suppressed throwables, while dropping every original message. It walks causes and suppressed
 * throwables at most [MAX_REDACTED_DEPTH] deep and [MAX_REDACTED] in all, a throwable's cause before what is suppressed
 * in it, and copies each throwable once, which stops on any cycle.
 */
@InternalWowApi
fun Throwable.redacted(): Throwable {
    val seen = Collections.newSetFromMap(IdentityHashMap<Throwable, Boolean>())
    seen.add(this)
    return redact(seen, depth = 0)
}

private fun Throwable.redact(seen: MutableSet<Throwable>, depth: Int): Throwable {
    // The cause goes through the constructor: a throwable constructed with a cause, even `null`, rejects initCause.
    val copy = RedactedCause(javaClass.name, cause?.takeIf { seen.takes(it, depth) }?.redact(seen, depth + 1))
    copy.stackTrace = stackTrace
    suppressed.forEach { if (seen.takes(it, depth)) copy.addSuppressed(it.redact(seen, depth + 1)) }
    return copy
}

/** Whether [next], met from a throwable [depth] deep, is copied: not copied yet, and within both bounds. */
private fun MutableSet<Throwable>.takes(next: Throwable, depth: Int): Boolean =
    depth < MAX_REDACTED_DEPTH && size < MAX_REDACTED && add(next)

/** How deep a copy goes, by causes and suppressed throwables alike. */
private const val MAX_REDACTED_DEPTH = 16

/** The most throwables a copy holds, itself included: a failure with more suppressed ones is told by the first. */
private const val MAX_REDACTED = 64

private class RedactedCause(type: String, cause: Throwable?) : RuntimeException(type, cause, true, true) {
    override fun fillInStackTrace(): Throwable = this
}
