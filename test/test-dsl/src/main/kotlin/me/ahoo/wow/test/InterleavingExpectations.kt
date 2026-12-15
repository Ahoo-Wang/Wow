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

package me.ahoo.wow.test

import me.ahoo.wow.api.aggregate.AggregateRef
import me.ahoo.wow.api.decide.Command
import me.ahoo.wow.spi.json.CommandBodyJson
import tools.jackson.databind.JsonNode
import java.util.IdentityHashMap

/**
 * The checks of [ProcessorSpec.whenCommitsInterleaved]: the command sequences each target aggregate receives when the
 * commits are handled in order ([inOrder]) and across every interleaving of the saga's separate subscriptions that the
 * runtime allows ([sequencesAt]).
 */
@WowTestDsl
class InterleavingExpectations internal constructor(
    /** The command sequence each target aggregate receives when the commits are handled in order. */
    val inOrder: Map<AggregateRef, List<Command<*>>>,
    private val perTarget: Map<AggregateRef, TargetInterleavings>,
) {
    /** The target aggregates the saga derives or calls commands for, in encounter order. */
    val targets: Set<AggregateRef> get() = inOrder.keys

    /**
     * Every distinct command sequence [target] can receive across the runtime-allowed interleavings of the saga's
     * separate subscriptions, starting with its [inOrder] sequence. Empty when the saga sends no command to [target].
     */
    fun sequencesAt(target: AggregateRef): List<List<Command<*>>> =
        perTarget[target]?.sequences.orEmpty()

    /**
     * Checks that every target aggregate receives the same command sequence in every runtime-allowed interleaving of
     * the saga's separate subscriptions as when the commits are handled in order. Fails naming each target that can
     * receive another sequence, for example `eshop-inventory.stock/(0)/p-1 can receive [ReleaseReservation, ReserveStock]`.
     */
    fun expectSameOrderAtEachTarget() {
        val races = perTarget.entries.mapNotNull { (target, interleavings) ->
            raceLine(target, interleavings)
        }
        if (races.isNotEmpty()) {
            throw AssertionError(
                "Separate subscriptions can interleave commands out of order:${StructuralDiff.lines(races)}",
            )
        }
    }

    /**
     * Checks that [target] receives the same command sequence in every runtime-allowed interleaving of the saga's
     * separate subscriptions as when the commits are handled in order.
     */
    fun expectSameOrderAt(target: AggregateRef) {
        val interleavings = perTarget[target] ?: return
        val race = raceLine(target, interleavings) ?: return
        throw AssertionError("Separate subscriptions can interleave commands out of order:\n  $race")
    }

    private fun raceLine(target: AggregateRef, interleavings: TargetInterleavings): String? {
        val differing = interleavings.differing
        if (differing.isEmpty()) return null
        val alternative = differing.first()
        val baseline = interleavings.inOrder
        val showBody = simpleNames(alternative) == simpleNames(baseline)
        val extra = differing.size - 1
        val detail = if (extra > 0) {
            val noun = if (extra == 1) "order" else "orders"
            " (and $extra more differing $noun; in order: ${format(baseline, showBody)})"
        } else {
            " (in order: ${format(baseline, showBody)})"
        }
        return "$target can receive ${format(alternative, showBody)}$detail"
    }

    private fun simpleNames(commands: List<Command<*>>): List<String> =
        commands.map { it.body.javaClass.simpleName }

    private fun format(commands: List<Command<*>>, showBody: Boolean): String =
        if (showBody) {
            StructuralDiff.texts(commands.map { it.body })
        } else {
            commands.joinToString(prefix = "[", postfix = "]") { it.body.javaClass.simpleName }
        }
}

/** Per-target baseline and distinct interleaved command sequences. */
internal data class TargetInterleavings(
    val inOrder: List<Command<*>>,
    val sequences: List<List<Command<*>>>,
    val differing: List<List<Command<*>>>,
)

/**
 * Computes every distinct command sequence each target aggregate can receive across the runtime-allowed interleavings
 * of a saga's separate subscriptions. Within one `(subscription, sourceAggregate)` stream, commands keep their commit
 * and emission order; across separate streams, commands can interleave arbitrarily.
 */
internal object Interleaver {
    private const val MAX_DIFFERING = 1023
    private const val MAX_VISITS = 10_000

    /** Canonical structural identity of a command's body as its target reads it. */
    private data class CommandKey(val type: Class<*>, val tree: JsonNode)

    private data class TaggedCommand(val command: Command<*>, val key: CommandKey)

    fun compute(
        inOrder: Map<AggregateRef, List<Command<*>>>,
        streamsByTarget: Map<AggregateRef, List<List<Command<*>>>>,
    ): Map<AggregateRef, TargetInterleavings> {
        val result = LinkedHashMap<AggregateRef, TargetInterleavings>(inOrder.size)
        inOrder.forEach { (target, baseline) ->
            val streams = streamsByTarget[target].orEmpty()
            result[target] = forTarget(baseline, streams)
        }
        return result
    }

    private fun forTarget(
        baseline: List<Command<*>>,
        streams: List<List<Command<*>>>,
    ): TargetInterleavings {
        if (streams.size <= 1) {
            return TargetInterleavings(baseline, listOf(baseline), emptyList())
        }
        val keyCache = IdentityHashMap<Command<*>, CommandKey>()
        fun keyOf(command: Command<*>): CommandKey = keyCache.getOrPut(command) {
            CommandKey(command.body.javaClass, CommandBodyJson.tree(command.body))
        }
        val taggedStreams = streams.map { stream -> stream.map { TaggedCommand(it, keyOf(it)) } }
        val distinctKeys = taggedStreams.asSequence().flatten().mapTo(HashSet()) { it.key }
        if (distinctKeys.size <= 1) {
            return TargetInterleavings(baseline, listOf(baseline), emptyList())
        }
        val baselineKeys = baseline.map(::keyOf)
        val seen = LinkedHashSet<List<CommandKey>>().apply { add(baselineKeys) }
        val differing = ArrayList<List<Command<*>>>()
        val totalLength = taggedStreams.sumOf { it.size }
        val positions = IntArray(taggedStreams.size)
        val current = ArrayList<TaggedCommand>(totalLength)
        var visits = 0

        fun explore() {
            if (differing.size >= MAX_DIFFERING || visits >= MAX_VISITS) return
            if (current.size == totalLength) {
                visits++
                val keys = current.map { it.key }
                if (seen.add(keys)) {
                    differing += current.map { it.command }
                }
                return
            }
            for (streamIndex in taggedStreams.indices.reversed()) {
                val pos = positions[streamIndex]
                val stream = taggedStreams[streamIndex]
                if (pos < stream.size) {
                    positions[streamIndex] = pos + 1
                    current += stream[pos]
                    explore()
                    current.removeAt(current.lastIndex)
                    positions[streamIndex] = pos
                    if (differing.size >= MAX_DIFFERING || visits >= MAX_VISITS) return
                }
            }
        }

        explore()
        return TargetInterleavings(baseline, listOf(baseline) + differing, differing)
    }
}
