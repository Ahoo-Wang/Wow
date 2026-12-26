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

package me.ahoo.wow.runtime

import kotlinx.coroutines.CancellationException

private val plainWrapper: (Throwable?) -> Throwable = { cause -> IllegalStateException("The wrapper.", cause) }

/** The failures that carry [fatal] without being it: a [wrapper] it caused, and one it was suppressed in (#11233). */
internal fun carrying(fatal: Throwable, wrapper: (Throwable?) -> Throwable = plainWrapper): List<Throwable> =
    listOf(wrapper(fatal), wrapper(null).apply { addSuppressed(fatal) })

/** The [wrapper] a stack overflow caused, which is not fatal however deep it is. */
internal fun overflown(wrapper: (Throwable?) -> Throwable = plainWrapper): Throwable = wrapper(StackOverflowError())

/** A cancellation a fatal error caused: whoever ended with that error reports it, not the one cancelled for it. */
internal fun cancelledByFatal(): CancellationException =
    CancellationException("Cancelled.", OutOfMemoryError("Not followed."))
