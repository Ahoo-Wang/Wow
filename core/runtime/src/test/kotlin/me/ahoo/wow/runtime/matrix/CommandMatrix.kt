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

package me.ahoo.wow.runtime.matrix

import me.ahoo.wow.test.matrix.MatrixKey

/** A change between version N and N+1 of `bank.account.Deposit`, the command half's rows (#7611). */
enum class CommandRow(override val key: String) : MatrixKey {
    /** N+1 adds `note: String? = null`, and the sender leaves it unset (#7534's first form, #7596). */
    ADDED_NULLABLE("added-nullable"),

    /** As [ADDED_NULLABLE], the sender giving `note`. */
    ADDED_NULLABLE_GIVEN("added-nullable-given"),

    /** N+1 adds `priority: Int = 0`, and the sender leaves it unset (#7534's second form, #7707). */
    ADDED_DEFAULTED("added-defaulted"),

    /** N+1 adds a computed getter, `doubled`, which no reader reads (#7596). */
    ADDED_COMPUTED("added-computed"),

    /** N+1 adds a write-only `pin: String? = null`, and the sender gives it (#7574, #7596). */
    ADDED_WRITE_ONLY("added-write-only"),

    /** N+1 renames `Deposit` to `PutDeposit`, keeping `Deposit` as an alias. */
    RENAMED("renamed"),

    /** Both versions read the aggregate's id from a write-only property of the body (#7657). */
    WRITE_ONLY_ID("write-only-id"),

    /** Both versions read the time the command declares from a write-only property of the body (#7672, #7703). */
    WRITE_ONLY_OCCURRED_AT("write-only-occurred-at"),

    /** A value the class reads into no property it writes (#7684): the generation refuses the class. */
    UNWRITTEN_READ("unwritten-read"),

    /** A stored `@OccurredAt` the class does not read (#7705): the generation refuses the class. */
    STORED_OCCURRED_AT("stored-occurred-at"),
}

/** How a command travels from its sender to the node that decides it: the command half's paths. */
enum class CommandPath(val key: String) {
    /** A node forwards the command to the owner of its partition. */
    FORWARD("forward"),

    /** A node writes the command to its context's command topic, which the owner's intake reads. */
    TOPIC("topic"),

    /** Another service's gateway relays the command, by its peer contract, to the context's command topic. */
    RELAY("relay"),

    /** An intake reads the command from the topic and re-routes it to the owner, on a hand-off. */
    REROUTE("reroute"),

    /** A schedule stores the command, and a timer of the context fires it to the context's own aggregate. */
    SCHEDULE("schedule"),

    /** The Kotlin client writes the command's body, which the context's port reads. */
    CLIENT("client"),
}

/**
 * Who runs which version along a [path]: the [sender] and the [receiver], the node that decides the command. Each path
 * both ways, and one same-version column as the matrix's own check that a cell commits.
 */
enum class CommandColumn(val path: CommandPath, val sender: Version, val receiver: Version) : MatrixKey {
    FORWARD_N1_N(CommandPath.FORWARD, Version.N1, Version.N),
    FORWARD_N_N1(CommandPath.FORWARD, Version.N, Version.N1),
    TOPIC_N1_N(CommandPath.TOPIC, Version.N1, Version.N),
    TOPIC_N_N1(CommandPath.TOPIC, Version.N, Version.N1),
    RELAY_N1_N(CommandPath.RELAY, Version.N1, Version.N),
    RELAY_N_N1(CommandPath.RELAY, Version.N, Version.N1),
    REROUTE_N1_N(CommandPath.REROUTE, Version.N1, Version.N),
    REROUTE_N_N1(CommandPath.REROUTE, Version.N, Version.N1),
    SCHEDULE_N1_N(CommandPath.SCHEDULE, Version.N1, Version.N),
    SCHEDULE_N_N1(CommandPath.SCHEDULE, Version.N, Version.N1),
    CLIENT_N1_N(CommandPath.CLIENT, Version.N1, Version.N),
    CLIENT_N_N1(CommandPath.CLIENT, Version.N, Version.N1),

    /** Both sides on N+1, along the forward: the matrix's own check that a cell commits. */
    SAME_VERSION(CommandPath.FORWARD, Version.N1, Version.N1),
    ;

    override val key: String =
        if (sender == receiver) "same-version" else "${path.key}-${sender.key}-${receiver.key}"
}

/** What a cell of the command half answers. */
sealed interface CommandAnswer {
    /** The receiver committed the command, holding every value its sender gave. */
    data object Committed : CommandAnswer

    /**
     * The receiver did not know the command's type and the sender committed it itself, holding every value it gave:
     * a forward the owner refused before it ran degrades to running on the sender's node.
     */
    data object CommittedBySender : CommandAnswer

    /** The command was refused, with [code], and never committed: a visible failure. */
    data class Refused(val code: String) : CommandAnswer

    /**
     * The command was parked and never committed, a visible failure: a timer that node-2's
     * [me.ahoo.wow.runtime.timer.TimerRunner] sent, retried and then wrote PARKED, its target in the failure ledger
     * ([CommandCell]'s schedule column).
     */
    data object Parked : CommandAnswer

    /**
     * The receiver committed the command while skipping [property], a value its sender gave: permitted ONLY for a
     * timer a node of N fires, its stored command read leniently (#7722, Art. 10 解); anywhere else, what the matrix
     * finds.
     */
    data class ValueSkipped(val property: String) : CommandAnswer

    /** Nothing answered: the receiver decided nothing and refused nothing, a command lost without a word. */
    data object Unanswered : CommandAnswer
}
