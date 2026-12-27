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

package me.ahoo.wow.runtime.node

import io.github.oshai.kotlinlogging.KotlinLogging
import me.ahoo.wow.api.annotation.InternalWowApi
import me.ahoo.wow.spi.Ddl
import me.ahoo.wow.spi.config.configCheck
import me.ahoo.wow.spi.log.Partitioner

/**
 * A topic one of a node's contexts owns: its name, the [partitions] it is created with, which counts it is refused at
 * ([count]), and what it is for, as a failed check says. A topic held to a log's count has as many partitions as a
 * log, so its count must be a valid one ([Partitioner.requirePartitions]).
 */
@InternalWowApi
data class TopicRequirement(val topic: String, val partitions: Int, val count: Count, val purpose: String) {
    init {
        require(partitions >= 1) { "A topic has at least one partition." }
        if (count != Count.ANY) {
            Partitioner.requirePartitions(partitions)
        }
    }

    /** The counts of partitions a topic may have. Cases may be added in a minor release. */
    @InternalWowApi
    enum class Count {
        /** Any count: a peer's command topic this node only sends to, or one that takes a ledger's commands alone. */
        ANY,

        /**
         * At least [partitions], the log's: a published stream's topic ([me.ahoo.wow.runtime.sink.TopicSink]) and a
         * receipts topic ([me.ahoo.wow.runtime.cluster.ReplyTo.partition]), each aggregate's records in the partition
         * the log gives it, so partitions added later stay empty.
         */
        AT_LEAST,

        /** Exactly [partitions], the log's: a command topic, whose partitions are the log's owners'. */
        EXACT,
    }
}

/**
 * Validates or creates a node's topics at its start, as [SourceTopics.ddl] says.
 *
 * **Adjacent-minor partition-count invariants**: published state-topic partition counts must remain a power of two
 * dividing `4096` ([Partitioner.MAX_PARTITIONS], at least the context's log partition count); command-topic partition
 * counts must equal the context's log partition count and never change over the cluster's lifetime.
 */
internal object NodeTopics {
    private val logger = KotlinLogging.logger {}

    /**
     * Prepares [requirements] in [topics]: under [Ddl.AUTO], creates the missing ones, then, under it or
     * [Ddl.VALIDATE], fails unless each exists with a count of partitions its [TopicRequirement.count] takes (exactly
     * its partitions, at least them, or any), saying every topic that is not as [node] needs it. A topic that exists is
     * never altered. Under [Ddl.NONE], does nothing.
     */
    suspend fun prepare(node: String, topics: SourceTopics, requirements: List<TopicRequirement>) {
        if (!topics.ddl.checks || requirements.isEmpty()) {
            return
        }
        val admin = checkNotNull(topics.admin) { "Topics are validated or created through an admin." }
        val names = requirements.mapTo(LinkedHashSet()) { it.topic }
        var found = admin.partitions(names)
        if (topics.ddl.creates) {
            val missing = requirements.filter { it.topic !in found }
            if (missing.isNotEmpty()) {
                admin.create(missing.associate { it.topic to it.partitions })
                logger.info {
                    "Node $node created the topics ${missing.joinToString { "${it.topic} (${it.partitions} partitions)" }}."
                }
                found = admin.partitions(names)
            }
        }
        var hasGrownCommand = false
        var hasOtherProblem = false
        val problems = requirements.mapNotNull { requirement ->
            val count = found[requirement.topic]
            when {
                count == null -> {
                    hasOtherProblem = true
                    "${requirement.topic} does not exist (${requirement.purpose})"
                }

                requirement.count == TopicRequirement.Count.EXACT && count != requirement.partitions -> {
                    if (count > requirement.partitions) hasGrownCommand = true else hasOtherProblem = true
                    "${requirement.topic} has $count partitions, not ${requirement.partitions} " +
                        "(${requirement.purpose})${autoCreateHint(count)}${grownHint(count, requirement.partitions)}"
                }

                requirement.count == TopicRequirement.Count.AT_LEAST && count < requirement.partitions -> {
                    hasOtherProblem = true
                    "${requirement.topic} has $count partitions, fewer than ${requirement.partitions} " +
                        "(${requirement.purpose})${autoCreateHint(count)}"
                }

                else -> null
            }
        }
        configCheck(
            problems.isEmpty(),
            TOPIC_DDL,
            topics.ddl.name.lowercase(),
            prepareFix(topics.ddl.creates, hasGrownCommand, hasOtherProblem),
        ) {
            "The topics of node $node are not as it needs them (topic DDL ${topics.ddl.name.lowercase()}): " +
                "${problems.joinToString("; ")}."
        }
    }

    private fun prepareFix(creates: Boolean, hasGrownCommand: Boolean, hasOtherProblem: Boolean): String {
        val generic = if (creates) {
            "A topic that exists is never altered: give it the partitions it needs by hand."
        } else {
            "Create them so, or let the node create the missing ones (topic DDL auto)."
        }
        return when {
            !hasGrownCommand -> generic
            !hasOtherProblem ->
                "Do not delete and recreate a grown command topic before exporting every command the intake has not " +
                    "taken, its extra partitions included: recover it as $RECOVERY says."

            else ->
                "For any grown command topic, do not delete and recreate it before exporting every command the " +
                    "intake has not taken, its extra partitions included (recover it as $RECOVERY says); for the " +
                    "others, ${generic.replaceFirstChar { it.lowercase() }}"
        }
    }

    /**
     * Fails unless each topic in [requirements] whose records are placed by the context's log, a published stream's or
     * the receipts topic, has at least that log's partitions in [topics], whatever the topic DDL says, as a command
     * topic of another count stops the node: each record goes to the partition the log gives its aggregate, sent by the
     * topic sink ([me.ahoo.wow.runtime.sink.TopicSink]) or by the target of a saga's command
     * ([me.ahoo.wow.runtime.cluster.ReplyTo.partition]), so a topic with fewer has no partition for some aggregates.
     * The counts are read through the admin when there is one, which creates no topic it is asked about.
     */
    suspend fun checkPlaced(requirements: List<TopicRequirement>, topics: SourceTopics) {
        val placed = requirements.filter { it.count == TopicRequirement.Count.AT_LEAST }
        if (placed.isEmpty()) return
        val counts = topics.admin?.partitions(placed.mapTo(LinkedHashSet()) { it.topic })
        placed.forEach { requirement ->
            val count = counts?.get(requirement.topic) ?: counts?.let { 0 }
                ?: topics.source.partitions(requirement.topic).size
            check(count >= requirement.partitions) {
                val found = if (count == 0) "does not exist" else "has $count partitions"
                "The topic ${requirement.topic} $found (${requirement.purpose}): it must have at least " +
                    "${requirement.partitions}, as many as the context's log, each aggregate's records going to its " +
                    "partition there${autoCreateHint(count)}. Create it so, or add partitions, before the service starts."
            }
        }
    }

    /** Hint appended to a partition-count refusal when [count] is not a valid Wow partition count. */
    internal fun autoCreateHint(count: Int): String =
        if (count > 0 && !Partitioner.isValidPartitions(count)) {
            " — probably created by the broker's topic auto-creation (num.partitions)"
        } else {
            ""
        }

    /**
     * Hint appended to the refusal of a command topic whose [count] is past the [partitions] of its log: it is not to
     * be created again before every unread command, its extra partitions included, is taken out of it.
     */
    internal fun grownHint(count: Int, partitions: Int): String =
        if (count > partitions) {
            " — a command topic cannot grow: no node reads the commands sent to its partitions $partitions and up, " +
                "so export every unread command and recover it as $RECOVERY says"
        } else {
            ""
        }

    /** Where Wow's documentation says how a command topic gets its log's partitions back with no command lost. */
    internal const val RECOVERY: String = "operate/kafka#recover-a-grown-command-topic"

    /** The key of the topics' DDL: whether the node creates the topics it misses. */
    private const val TOPIC_DDL: String = "wow.kafka.ddl"
}
