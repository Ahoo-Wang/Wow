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

package me.ahoo.wow.spi.observation

import me.ahoo.wow.api.annotation.InternalWowApi
import me.ahoo.wow.api.annotation.WowSpi

/**
 * A [step] of the node's own work failed and the node went on without it (#11565): a check at its start that refuses
 * nothing, or a step of its background work or of its stop. [target] is what the step was about, such as a store, a
 * topic, an aggregate type, a lease group or a peer service; it is text, the application's names, and blank when the
 * step is the node's as a whole. [error] is the class of the exception, its full name, never its message, which may
 * name hosts or carry data.
 */
@WowSpi
class NodeStepFailed @InternalWowApi constructor(
    val step: Step,
    val target: String,
    val error: String,
) : ObservedEvent() {
    override fun fields() = listOf("step" to step, "target" to target, "error" to error)

    /**
     * Which step failed: the checks at the node's start, up to [UNMODELLED_LOG_TYPES], which the node's health keeps
     * too, then the steps of its background work and of its stop.
     *
     * Cases may be added in a minor release, so a `when` over it keeps an `else` branch.
     */
    enum class Step(val value: String) {
        /** The start's check of a store server's version. */
        SERVER_VERSION("server-version"),

        /** The start's check of a log against its store's catalog. */
        LOG_CATALOG("log-catalog"),

        /** The start's check that a topic survives the loss of a broker. */
        TOPIC_DURABILITY("topic-durability"),

        /** The start's check of the topic the failure ledger is published to. */
        LEDGER_TOPIC("ledger-topic"),

        /** The start's check of a log for commits outside its type's fixed tenant. */
        FIXED_TENANTS("fixed-tenants"),

        /** The start's check of a log store for aggregate types the service's model does not know. */
        UNMODELLED_LOG_TYPES("unmodelled-log-types"),

        /** A step of a partition's start or of the way out of it. */
        PARTITION_STEP("partition-step"),

        /** The halt of a partition's subscriptions, their checkpoints saved. */
        PARTITION_HALT("partition-halt"),

        /** A step of the node's stop. */
        NODE_STOP("node-stop"),

        /** The spread of a new collection over the shards of its store. */
        SHARD_SPREAD("shard-spread"),

        /** The sealing of a block of the log that its node left unfinished, which a tail waits for. */
        TAIL_SEAL("tail-seal"),

        /** The deletion of the membership records long expired in a lease store. */
        LEASE_CLEANUP("lease-cleanup"),

        /** The lookup of a peer service's nodes. */
        PEER_DISCOVERY("peer-discovery"),

        /** The read of a peer service's Manifest. */
        PEER_MANIFEST("peer-manifest"),
    }

    companion object {
        /** The failure of [step] on [target] with [failure], of which the class alone is kept. */
        @InternalWowApi
        fun of(step: Step, target: String, failure: Throwable): NodeStepFailed =
            NodeStepFailed(step, target, failure.javaClass.name)
    }
}
