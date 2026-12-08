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

package me.ahoo.wow.spi.auth

import me.ahoo.wow.api.annotation.InternalWowApi
import me.ahoo.wow.api.result.FrameworkCodes

/**
 * An authorizer's answer — for a command, a service route, or a read: [Allowed], or [Denied] with a [Denied.code] and
 * a [Denied.message].
 *
 * Cases may be added in a minor release, so a `when` over it keeps an `else` branch.
 */
sealed interface Authorization {
    data object Allowed : Authorization

    /**
     * A refusal of the caller, answered with [code] (`wow.auth.forbidden`, 403, by default) and [message].
     *
     * Any non-blank code is accepted — a framework code (`wow.*`) or an application's own code — so command, service
     * route, and read authorizers share one rule. Over HTTP the status comes from the host's error status table
     * (configured override, context error table, framework error table, or 422 for an undeclared application code).
     *
     * Fields may be added: construct one with [of]; the constructor is internal to Wow.
     */
    class Denied @InternalWowApi constructor(
        val message: String,
        val code: String = FrameworkCodes.AUTH_FORBIDDEN,
    ) : Authorization {
        init {
            require(code.isNotBlank()) { "A denial has a code." }
        }

        override fun equals(other: Any?): Boolean =
            this === other || other is Denied && valueFields() == other.valueFields()

        override fun hashCode(): Int = valueFields().hashCode()

        override fun toString(): String = "Denied(message=$message, code=$code)"

        private fun valueFields(): List<Any?> = listOf(message, code)

        companion object {
            /** A Denied of the given fields; parameters added later come last, with a default. */
            @JvmStatic
            @JvmOverloads
            fun of(message: String, code: String = FrameworkCodes.AUTH_FORBIDDEN): Denied = Denied(message, code)
        }
    }
}
