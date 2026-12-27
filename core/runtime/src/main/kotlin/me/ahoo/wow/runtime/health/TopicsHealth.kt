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

package me.ahoo.wow.runtime.health

import me.ahoo.wow.runtime.node.CommandTopic
import me.ahoo.wow.runtime.node.ServiceNode
import me.ahoo.wow.runtime.source.InvalidTopicPartitionsException
import me.ahoo.wow.runtime.source.TopicSubscriptions
import me.ahoo.wow.runtime.source.UnadoptedCheckpointsException

/**
 * The `topics` component of a node's health ([NodeHealth]), as healthy as the worst of the topics the node reads, each
 * under its name:
 *
 * - each topic its subscriptions read, by where it is in joining its lease group: `UP` once it reads, `DOWN` while it
 *   joins when [HealthOptions.topicsRequired] and `DEGRADED` otherwise; `UP`, marked `standby`, while a node on standby
 *   has not joined it.
 * - each command topic its intakes read: `DEGRADED` while its partitions are not its log's
 *   ([me.ahoo.wow.runtime.node.CommandTopics]), with how many it has (0: it does not exist), how many it must have and
 *   since when; `UP` otherwise. Never `DOWN`, so it is never why the node is not ready: the partitions the log has
 *   still serve their aggregates, which taking the node out of service would end, and a restart refuses the topic.
 */
internal object TopicsHealth {
    fun of(node: ServiceNode, options: HealthOptions): ComponentHealth = ComponentHealth.of(
        NodeHealth.TOPICS,
        node.topicSubscriptions.map { (topic, subscriptions) -> read(topic, subscriptions, node, options) } +
            node.commandTopics.states.map { commands(it, node) },
    )

    private fun read(
        topic: String,
        subscriptions: TopicSubscriptions,
        node: ServiceNode,
        options: HealthOptions,
    ): ComponentHealth {
        val state = subscriptions.joinState
        val standby = state == TopicSubscriptions.JoinState.STOPPED && node.standby
        val status = when (state) {
            TopicSubscriptions.JoinState.READING -> HealthStatus.UP
            TopicSubscriptions.JoinState.JOINING ->
                if (options.topicsRequired) HealthStatus.DOWN else HealthStatus.DEGRADED

            TopicSubscriptions.JoinState.STOPPED -> if (standby) HealthStatus.UP else HealthStatus.DOWN
        }
        val details = linkedMapOf<String, Any?>(
            "state" to state.name,
            "subscriptions" to subscriptions.subscriptions.map { it.name },
            "joinFailures" to subscriptions.joinFailures,
        )
        if (standby) {
            details[NodeHealth.STANDBY] = true
        }
        subscriptions.lastJoinFailure?.let { failure ->
            details["lastJoinFailure"] = failure::class.java.simpleName
            // A refusal the operator answers: unadopted checkpoints, or a non-Wow partition count.
            if (failure is UnadoptedCheckpointsException || failure is InvalidTopicPartitionsException) {
                details["refusal"] = failure.message
            }
        }
        return ComponentHealth(topic, status, details)
    }

    private fun commands(topic: CommandTopic, node: ServiceNode): ComponentHealth {
        // Read once: the watch may change it meanwhile.
        val mismatch = topic.mismatch
        val details = linkedMapOf<String, Any?>(
            "context" to topic.context,
            "partitions" to (mismatch?.partitions ?: topic.expected),
            "expectedPartitions" to topic.expected,
        )
        if (mismatch != null) {
            details["since"] = mismatch.since.toString()
            if (mismatch.recreated) {
                details["recreated"] = true
            }
        }
        if (node.standby) {
            details[NodeHealth.STANDBY] = true
        }
        return ComponentHealth(
            topic.topic,
            if (mismatch == null) HealthStatus.UP else HealthStatus.DEGRADED,
            details,
        )
    }
}
