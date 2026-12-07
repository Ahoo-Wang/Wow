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

package me.ahoo.wow.kafka

import me.ahoo.wow.spi.subscription.FailureClass
import me.ahoo.wow.spi.subscription.FailureClassifier

/**
 * Classifies raw Apache Kafka client exceptions thrown by application handlers (or outside the transport's own
 * wrappers): unreachable brokers and authentication/authorization failures are [FailureClass.SYSTEMIC], and
 * permanently refused records or topics are [FailureClass.UNRECOVERABLE]. Any other failure is left to the remaining
 * classifiers.
 *
 * Discovered via `ServiceLoader` from `META-INF/services/me.ahoo.wow.spi.subscription.FailureClassifier`.
 */
internal class KafkaFailureClassifier : FailureClassifier {
    override fun classify(failure: Throwable): FailureClass? = when {
        KafkaFailures.isUnavailable(failure) || KafkaFailures.isAuthFailure(failure) -> FailureClass.SYSTEMIC
        KafkaFailures.isRefused(failure) -> FailureClass.UNRECOVERABLE
        else -> null
    }
}
