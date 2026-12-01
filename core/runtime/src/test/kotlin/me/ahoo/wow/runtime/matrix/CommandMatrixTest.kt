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

import kotlinx.coroutines.runBlocking
import me.ahoo.wow.api.result.FrameworkCodes
import me.ahoo.wow.manifest.AggregateManifest
import me.ahoo.wow.manifest.CommandManifest
import me.ahoo.wow.manifest.ContextManifest
import me.ahoo.wow.manifest.Manifest
import me.ahoo.wow.manifest.StateManifest
import me.ahoo.wow.manifest.tools.ManifestJson
import me.ahoo.wow.manifest.tools.ManifestTools
import me.ahoo.wow.runtime.cluster.Account
import me.ahoo.wow.test.matrix.Cell
import me.ahoo.wow.test.matrix.KnownDifference
import me.ahoo.wow.test.matrix.Matrix
import org.junit.jupiter.api.DynamicTest
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestFactory
import java.nio.file.Files

/**
 * A sender and a receiver on adjacent versions of a contract lose no command and no value (#7611, the command half):
 * each row a change between version N and N+1 of a command, each column a path a command takes between the node that
 * admits it and the node that decides it, one way or the other ([CommandColumn]), each cell run end to end
 * ([CommandCell]). Every command is committed with every value its sender gave, or refused or parked visibly, never
 * committed without one, and never lost without a word.
 *
 * - A property N+1 adds is taken by a node of N while unset: nullable, it travels as `null`, which the forward and the
 *   topic read as absent; computed, it is not written. Given a value, or with a default that is not `null`, a node of
 *   N refuses it as an unknown property (#7534, #7707): the build reports the defaulted form.
 * - The Kotlin client's body reaches a port, which refuses an unknown `null` too: a client upgraded before its
 *   service has its command refused, never committed without a value.
 * - A schedule refuses a command holding a write-only value that is not null when it is set (#7596).
 * - A command renamed on N+1, sent under its new name, is unknown to a node of N: refused, or, a timer's, parked.
 * - A class that reads a value no writer carries, or a stored time no forward carries, never reaches a node: the
 *   generation refuses it (#7684, #7705), which the out-of-contract cells assert.
 *
 * A cell that answers otherwise on `main` is listed in [KNOWN] with the issue that holds it, and asserts it still does.
 */
class CommandMatrixTest {
    private val matrix = Matrix(
        rows = CommandRow.entries,
        columns = CommandColumn.entries,
        known = KNOWN,
        rule = { row, column, answer ->
            val expected = expected(row, column)
            if (!expected.passes(answer)) {
                throw AssertionError("${row.key} × ${column.key}: expected $expected, was $answer")
            }
        },
        answer = { row, column ->
            outOfContract(row) ?: Cell.Answered(runBlocking { CommandCell(row, column).answer() })
        },
    )

    @TestFactory
    fun `every command is committed with every value its sender gave, or fails visibly`(): List<DynamicTest> =
        matrix.cells().map { DynamicTest.dynamicTest(it.name) { it.run() } }

    @Test
    fun `the known differences name existing cells, each once, each a difference`() = matrix.checkKnown()

    /** What a cell is held to: [answer] exactly, or, where the contract leaves it open, any visible failure. */
    private sealed interface Expected {
        fun passes(answer: CommandAnswer): Boolean

        data class Exactly(val answer: CommandAnswer) : Expected {
            override fun passes(answer: CommandAnswer) = answer == this.answer
        }

        /** Refused or parked, never committed without a value, nor unanswered. */
        data object Visible : Expected {
            override fun passes(answer: CommandAnswer) =
                answer is CommandAnswer.Refused || answer == CommandAnswer.Parked
        }
    }

    companion object {
        private val COMMITTED = Expected.Exactly(CommandAnswer.Committed)
        private val MALFORMED = Expected.Exactly(CommandAnswer.Refused(FrameworkCodes.COMMAND_MALFORMED))
        private val UNHANDLED = Expected.Exactly(CommandAnswer.Refused(FrameworkCodes.COMMAND_UNHANDLED))
        private val SCHEDULE_REFUSES = Expected.Exactly(CommandAnswer.Refused(CommandCell.SCHEDULE_REFUSAL))

        /** A forward the owner refused for a type it does not know degrades to running on the sender's node. */
        private val BY_SENDER = Expected.Exactly(CommandAnswer.CommittedBySender)

        /**
         * The cells that answer otherwise on `main`, each with the issue that holds it:
         * - #7722: a node of N fires a schedule a node of N+1 stored to its own context, its body read leniently, as
         *   the context reads its stored events, so the value N+1 gave is dropped and the command commits without it.
         */
        val KNOWN: List<KnownDifference<CommandAnswer>> = listOf(
            KnownDifference(
                CommandRow.ADDED_NULLABLE_GIVEN.key,
                CommandColumn.SCHEDULE_N1_N.key,
                7722,
                CommandAnswer.CommittedWithout("note"),
            ),
        )

        /** What the contract promises a cell. */
        private fun expected(row: CommandRow, column: CommandColumn): Expected {
            val path = column.path
            // A schedule refuses a write-only value that is not null whatever the versions (#7596).
            val writeOnly = row == CommandRow.WRITE_ONLY_ID || row == CommandRow.WRITE_ONLY_OCCURRED_AT
            if (path == CommandPath.SCHEDULE && writeOnly) return SCHEDULE_REFUSES
            return if (column.receiver == Version.N1) COMMITTED else onN(row, path)
        }

        /** What a receiver of N, sent [row]'s command of N+1 along [path], is held to. */
        private fun onN(row: CommandRow, path: CommandPath): Expected =
            when (row) {
                CommandRow.ADDED_NULLABLE -> if (path == CommandPath.CLIENT) MALFORMED else COMMITTED
                // #7722 decides between a refusal and a park: either passes until it lands. Then this cell reads
                // the answer #7722 names, refused with its code or parked, as Exactly, and Visible goes.
                CommandRow.ADDED_NULLABLE_GIVEN -> if (path == CommandPath.SCHEDULE) Expected.Visible else MALFORMED
                CommandRow.ADDED_DEFAULTED -> if (path == CommandPath.SCHEDULE) COMMITTED else MALFORMED
                CommandRow.ADDED_COMPUTED -> COMMITTED
                CommandRow.ADDED_WRITE_ONLY -> if (path == CommandPath.SCHEDULE) SCHEDULE_REFUSES else MALFORMED
                CommandRow.RENAMED -> renamedOnN(path)

                CommandRow.WRITE_ONLY_ID, CommandRow.WRITE_ONLY_OCCURRED_AT -> COMMITTED

                CommandRow.UNWRITTEN_READ, CommandRow.STORED_OCCURRED_AT -> error("${row.key} is out of contract")
            }

        /**
         * A command renamed on N+1, sent under its new name, which a receiver of N does not know: refused, or a timer's
         * parked; a forward the owner refused before it ran degrades, so the sender's node, which holds the type, runs
         * it itself.
         */
        private fun renamedOnN(path: CommandPath): Expected = when (path) {
            CommandPath.SCHEDULE -> Expected.Exactly(CommandAnswer.Parked)
            CommandPath.FORWARD, CommandPath.REROUTE -> BY_SENDER
            else -> UNHANDLED
        }

        /**
         * The rows no node meets, since the generation refuses their class: each cell asserts the refusal, so it fails
         * once the generation lets such a class through.
         */
        private fun outOfContract(row: CommandRow): Cell.OutOfContract? = when (row) {
            CommandRow.UNWRITTEN_READ -> Cell.OutOfContract("the generation refuses a value no writer carries: #7684") {
                refused(HiddenPinMatrixDeposit::class.java, null, "read a value the body a node writes leaves out")
            }

            CommandRow.STORED_OCCURRED_AT -> Cell.OutOfContract(
                "the generation refuses a time no forward carries: #7705"
            ) {
                refused(WrittenOnlyMatrixDeposit::class.java, "openedAt", "is stored, and only Wow's JSON writes it")
            }

            else -> null
        }

        /** Completes a fragment whose deposit is [type], as a build does, and asserts it is refused with [reason]. */
        private fun refused(type: Class<*>, occurredAt: String?, reason: String) {
            val fragment = Manifest(
                contexts = listOf(
                    ContextManifest(
                        "bank",
                        aggregates = listOf(
                            AggregateManifest(
                                "account",
                                state = StateManifest(Manifest.schemaRef(Account::class.java.name)),
                                commands = listOf(
                                    CommandManifest(
                                        "Deposit",
                                        schema = Manifest.schemaRef(type.name),
                                        occurredAtProperty = occurredAt,
                                    ),
                                ),
                            ),
                        ),
                    ),
                ),
            )
            val directory = Files.createTempDirectory("command-matrix")
            val input = directory.resolve("fragment.json").toFile().also { ManifestJson.write(fragment, it) }
            val failure = runCatching {
                ManifestTools.completeFragment(input, directory.resolve("completed.json").toFile(), emptyMap())
            }.exceptionOrNull()
            if (failure !is IllegalStateException || failure.message?.contains(reason) != true) {
                throw AssertionError("the generation no longer refuses ${type.name} ($reason): $failure")
            }
        }
    }
}
