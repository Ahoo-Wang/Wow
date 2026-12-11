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

package me.ahoo.wow.thirdparty

/**
 * Simulates a third-party library outside an aggregate's own package tree throwing plain `IllegalArgumentException`
 * or `IllegalStateException`: neither may masquerade as a domain refusal.
 */
internal object ThirdPartyGuards {
    fun throwIllegalArgument(message: String): Nothing = throw IllegalArgumentException(message)

    fun requireInsideLibrary(message: String): Nothing {
        require(false) { message }
        throw AssertionError("unreachable")
    }

    fun throwIllegalState(message: String): Nothing = throw IllegalStateException(message)
}
