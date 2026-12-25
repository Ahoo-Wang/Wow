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
 * A message-free copy of this throwable: preserves each throwable's class name (as the copy's message) and stack trace
 * while dropping every original message and suppressed throwable, walking at most [MAX_REDACTED_CAUSES] causes deep
 * and stopping on any cycle.
 */
@InternalWowApi
fun Throwable.redacted(): Throwable {
    val first = cause?.takeIf { it !== this }
    if (first == null) {
        return RedactedCause(javaClass.name, null).also { copy -> copy.stackTrace = stackTrace }
    }
    val seen = Collections.newSetFromMap(IdentityHashMap<Throwable, Boolean>())
    seen.add(this)
    seen.add(first)
    return RedactedCause(javaClass.name, first.redact(seen, depth = 1)).also { copy -> copy.stackTrace = stackTrace }
}

private fun Throwable.redact(seen: MutableSet<Throwable>, depth: Int): Throwable {
    val next = if (depth < MAX_REDACTED_CAUSES) cause?.takeIf { seen.add(it) } else null
    // The cause goes through the constructor: a throwable constructed with a cause, even `null`, rejects initCause.
    return RedactedCause(javaClass.name, next?.redact(seen, depth + 1)).also { copy -> copy.stackTrace = stackTrace }
}

private const val MAX_REDACTED_CAUSES = 16

private class RedactedCause(type: String, cause: Throwable?) : RuntimeException(type, cause, false, true) {
    override fun fillInStackTrace(): Throwable = this
}
