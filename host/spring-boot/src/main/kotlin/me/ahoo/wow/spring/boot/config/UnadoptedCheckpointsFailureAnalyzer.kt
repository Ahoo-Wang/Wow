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

import me.ahoo.wow.runtime.source.UnadoptedCheckpointsException
import org.springframework.boot.diagnostics.AbstractFailureAnalyzer
import org.springframework.boot.diagnostics.FailureAnalysis

/**
 * Reports an [UnadoptedCheckpointsException] at startup: every topic refused, the checkpoints each keeps under no
 * incarnation, and the operator's ways out, instead of a stack of lifecycle failures (#8064).
 */
internal class UnadoptedCheckpointsFailureAnalyzer : AbstractFailureAnalyzer<UnadoptedCheckpointsException>() {
    override fun analyze(rootFailure: Throwable, cause: UnadoptedCheckpointsException): FailureAnalysis =
        FailureAnalysis(
            "Wow does not start the subscriptions of ${cause.refused.joinToString { it.topic }}: ${cause.reason}",
            cause.fix,
            cause
        )
}
