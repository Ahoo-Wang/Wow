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

package me.ahoo.wow.spring.boot.config

import me.ahoo.wow.spi.config.WowConfigurationException
import org.springframework.boot.diagnostics.AbstractFailureAnalyzer
import org.springframework.boot.diagnostics.FailureAnalysis
import org.springframework.core.Ordered

/**
 * Reports a [WowConfigurationException] at startup: the key, its value, what is wrong, and what to change. Runs ahead
 * of [WowBindFailureAnalyzer] and Spring Boot's bind analyzer so a [WowConfigurationException] thrown during a bind is
 * answered with its own key, value and fix (#8080).
 */
internal class WowConfigurationFailureAnalyzer :
    AbstractFailureAnalyzer<WowConfigurationException>(),
    Ordered {
    override fun getOrder(): Int = Ordered.HIGHEST_PRECEDENCE

    override fun analyze(rootFailure: Throwable, cause: WowConfigurationException): FailureAnalysis =
        FailureAnalysis(
            buildString {
                appendLine("Wow's configuration is invalid: ${cause.reason}")
                appendLine()
                append("    Property: ${cause.key}")
                cause.value?.let { append("\n    Value: $it") }
            },
            cause.fix,
            cause,
        )
}

/** The fix of a `wow.aggregates.[<key>]` that names no aggregate type. */
internal const val AGGREGATE_KEY_FIX: String = "Name an aggregate type as <context>.<aggregate>."
