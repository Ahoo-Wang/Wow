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
 * wrappers), as [KafkaFailures] tells them apart for the transport itself:
 *
 * - [FailureClass.SYSTEMIC], what Kafka cannot take now ([KafkaFailures.isUnavailable]): a broker or coordinator not
 *   available, a disconnection, a timeout, too few replicas in sync, before the append or after it, and what the
 *   client answers by fetching the metadata again: no leader or another one, a network failure, a replica's storage
 *   that failed, a topic, partition or topic id the broker does not know. So are credentials or permissions refused
 *   ([KafkaFailures.isAuthFailure]): the node's configuration, not the entry.
 * - [FailureClass.UNRECOVERABLE], what the broker will never take as it is ([KafkaFailures.isRefused]): a record or
 *   batch too large, a record it calls invalid, a topic name it does not take.
 * - `null`, any other failure, left to the remaining classifiers.
 *
 * A topic the broker does not know (`UnknownTopicOrPartitionException`) is systemic, as it is unavailable to the
 * transport: the client says the same of a topic whose metadata has not reached the broker it asked, and parking an
 * aggregate for that would be wrong. It does not hold a partition up for ever where a handler writes to a topic that
 * is not there: while other aggregates keep resuming the partition, the entry spends its own in-place retry budget
 * (`max-in-place-duration`) and then parks ([FailureClass.SYSTEMIC]).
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
