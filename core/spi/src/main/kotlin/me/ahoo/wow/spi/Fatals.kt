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

/**
 * Which failures are fatal to the JVM, one definition for every layer (#7537): what an attempt, a guard around an
 * extension, or a node's loop must let pass instead of counting it a failure of its own.
 */
@InternalWowApi
object Fatals {
    /**
     * Whether [failure] is fatal: a [VirtualMachineError] but a [StackOverflowError], which unwinds its own thread
     * alone and fails the work that met it like any other error. Any other throwable, an [Error] such as a
     * [LinkageError] or a [NotImplementedError] included, is not. A cancellation is not fatal either: whether it passes
     * is the guard's to decide, and only the caller's own cancellation does.
     */
    @JvmStatic
    fun isFatal(failure: Throwable): Boolean = failure is VirtualMachineError && failure !is StackOverflowError
}
