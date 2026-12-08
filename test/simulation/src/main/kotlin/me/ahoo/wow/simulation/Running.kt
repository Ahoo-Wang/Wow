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
package me.ahoo.wow.simulation

import kotlinx.coroutines.ThreadContextElement
import kotlin.coroutines.CoroutineContext

/**
 * The command whose execution runs on the scheduler's thread now, set while a coroutine that carries it runs: what a
 * take of a node's state cache is attributed to ([RecordingStateCache]). A node runs a command in its caller's
 * coroutine, and a batch in its leader's, so a batch's take is its leader's.
 */
class Running(private val commandId: String) : ThreadContextElement<String?> {
    override val key: CoroutineContext.Key<Running> get() = Key

    override fun updateThreadContext(context: CoroutineContext): String? = CURRENT.get().also { CURRENT.set(commandId) }

    override fun restoreThreadContext(context: CoroutineContext, oldState: String?) = CURRENT.set(oldState)

    companion object Key : CoroutineContext.Key<Running> {
        private val CURRENT = ThreadLocal<String?>()

        /** The command running on this thread now; null outside any execution. */
        fun current(): String? = CURRENT.get()
    }
}
