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

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import java.io.Closeable

/**
 * Runs [read], a call that blocks (a read of the 9.x store through its synchronous driver, say), on the IO
 * dispatcher, so the coroutine that waits for it does not hold one of the default dispatcher's threads.
 */
internal suspend fun <T> blocking(read: () -> T): T = withContext(Dispatchers.IO) { read() }

/**
 * Opens a resource with [open] and closes it as `use` does, both off the run's own thread ([blocking]), whatever
 * [block] ends with. The open and the close run under [NonCancellable]: [blocking] alone throws on its return once the
 * run was cancelled while the call ran, dropping what it opened unclosed; here [block] receives it, stops at its first
 * cancellable suspension point, and the close runs to its end. Only a file of the tool's own is opened and closed this
 * way: a call that waits on the network or on a lock another process holds would make the run's cancel wait for it.
 */
internal suspend fun <R : Closeable?, T> blockingUse(open: () -> R, block: suspend (R) -> T): T {
    val resource = withContext(NonCancellable) { blocking(open) }
    val result = try {
        block(resource)
    } catch (@Suppress("TooGenericExceptionCaught") failure: Throwable) {
        withContext(NonCancellable) {
            blocking {
                try {
                    resource?.close()
                } catch (@Suppress("TooGenericExceptionCaught") closing: Throwable) {
                    failure.addSuppressed(closing)
                }
            }
        }
        throw failure
    }
    withContext(NonCancellable) { blocking { resource?.close() } }
    return result
}
