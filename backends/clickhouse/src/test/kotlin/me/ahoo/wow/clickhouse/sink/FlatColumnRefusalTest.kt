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

package me.ahoo.wow.clickhouse.sink

import kotlinx.coroutines.test.runTest
import me.ahoo.test.asserts.assert
import me.ahoo.wow.clickhouse.ClickHouseFailureDescriber
import me.ahoo.wow.clickhouse.sink.SinkFixtures.recordOf
import me.ahoo.wow.spi.Ddl
import me.ahoo.wow.spi.StorageRefusedException
import me.ahoo.wow.spi.state.PublishedState
import me.ahoo.wow.spi.state.StateEventRecord
import org.junit.jupiter.api.DynamicTest
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestFactory

/**
 * A number of the state ClickHouse does not hold refuses its commit, by name and for good, before anything is sent:
 * ClickHouse would cut it, read it as 0, or read nothing of the state, and say nothing (#10400).
 */
class FlatColumnRefusalTest {
    private val manifest = StateSpellings.inline(ExactNumbers.PROPERTIES)

    private fun sinkOver(statements: ClickHouseStatements): ClickHouseSink =
        ClickHouseSinks(statements, manifest, ClickHouseSinkOptions(ddl = Ddl.NONE))
            .sinkOf(StateSpellings.WALLET.context, StateSpellings.WALLET.name)

    /** A record whose state is a tree, or the codec's [text], as the subscription hands it. */
    private fun walletOf(id: String, state: String, text: Boolean = true): StateEventRecord {
        val tree = recordOf(id = id, state = state, type = StateSpellings.WALLET)
        return if (text) tree.copyWith(state = PublishedState.ofText(1, "fingerprint-1", state)) else tree
    }

    @TestFactory
    fun `a number its column does not hold should refuse its commit, naming the commit and the property`() =
        ExactNumbers.BEYOND.flatMap { row -> listOf(true, false).map { row to it } }.map { (row, text) ->
            val (property, number, why) = row
            DynamicTest.dynamicTest("$property, $why, of a state's ${if (text) "text" else "tree"}") {
                runTest {
                    val statements = RecordingStatements()
                    val sink = sinkOver(statements)
                    val fits = walletOf("w-1", """{"$property":1}""", text)
                    val beyond = walletOf("w-2", """{"note":"n","$property":$number}""", text)
                    val refusal = runCatching { sink.write(listOf(fits, beyond)) }.exceptionOrNull()
                    // Refused for good, so the subscription parks the aggregate at once, and writes the other alone.
                    refusal.assert().isInstanceOf(StorageRefusedException::class.java)
                    refusal?.message.assert().contains("shop.wallet/tenant-1/w-2@1", "its state's $property has a")
                        .doesNotContain("w-1", number)
                    // What the entry it parks with says, which never holds a failure's message.
                    refusal?.cause?.let(ClickHouseFailureDescriber()::describe)?.text.assert()
                        .isEqualTo("state property '$property' has a number clickhouse does not hold")
                    statements.inserts.assert().isEmpty()
                    sink.write(listOf(fits))
                    statements.inserts.size.assert().isEqualTo(1)
                }
            }
        }

    @TestFactory
    fun `a number its column holds, and what is no column, should be written`(): List<DynamicTest> {
        val unbounded = listOf(
            // What is no exact number's column takes what a double holds.
            Triple("rate", "1.7976931348623157E308", "a double"),
            Triple("rate", "\"NaN\"", "a double that is not-a-number"),
            Triple("rate", "0.${"1".repeat(1001)}", "more digits than Jackson reads of a number by default"),
            Triple(
                "unknown",
                """{"deep":0.${"1".repeat(1001)}}""",
                "more digits than Jackson reads by default, deep in what is no property",
            ),
            Triple("lines", "[1E+300,{\"amount\":1E-300}]", "a list"),
            Triple("maybeAmount", "null", "nothing"),
            Triple("unknown", "1E+300", "no property of the schema"),
        )
        return (ExactNumbers.HELD + unbounded).map { (property, number, why) ->
            DynamicTest.dynamicTest("$property, $why") {
                runTest {
                    val statements = RecordingStatements()
                    val states = listOf("""{"$property":$number}""", "{}")
                    sinkOver(statements).write(states.mapIndexed { at, state -> walletOf("w-$at", state) })
                    statements.inserts.size.assert().isEqualTo(1)
                }
            }
        }
    }

    @Test
    fun `a record without its state should be written`() = runTest {
        val statements = RecordingStatements()
        sinkOver(statements).write(listOf(recordOf(state = null, type = StateSpellings.WALLET)))
        statements.inserts.size.assert().isEqualTo(1)
    }
}
