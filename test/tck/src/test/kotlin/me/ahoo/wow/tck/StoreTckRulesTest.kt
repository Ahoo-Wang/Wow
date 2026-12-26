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

package me.ahoo.wow.tck

import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.spi.Ddl
import me.ahoo.wow.spi.log.EventStreamRecord
import me.ahoo.wow.spi.store.Store
import me.ahoo.wow.spi.store.StoreConfig
import me.ahoo.wow.spi.store.StoreProvider
import org.junit.jupiter.api.DynamicTest
import org.junit.jupiter.api.DynamicTest.dynamicTest
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestFactory
import org.junit.jupiter.api.assertThrows
import org.opentest4j.TestAbortedException

/**
 * The cases [StoreTck] holds a whole store to, run against a [FakeStore]: each passes with a right one, and fails with
 * the one that breaks its rule. A case nothing can fail holds no backend to anything.
 */
class StoreTckRulesTest {
    /**
     * The kit over a [FakeStore] with [flaw], whose instances share one storage unless each is [forgetful]. Abstract, so
     * that JUnit takes neither it nor an anonymous subclass ([kit]) for a test class.
     */
    private abstract class Kit(private val flaw: Flaw, private val forgetful: Boolean) : StoreTck() {
        private val storage = FakeStorage()

        override fun config(): StoreConfig = StoreConfig.of("fake", "fake")

        override fun provider(type: String): StoreProvider = object : StoreProvider {
            override val type: String = "fake"

            override fun available(config: StoreConfig): Boolean = false

            override fun open(config: StoreConfig): Store =
                FakeStore(config, if (forgetful) FakeStorage() else storage, flaw)
        }

        /** Its log finds a request by its aggregate alone, so it claims. */
        override val requestKeySpansType: Boolean = false

        override fun refused(stream: EventStreamRecord): EventStreamRecord? = null

        override fun laterFormat(port: StorePort, type: AggregateType): LaterFormat {
            val structure = FakeStore.structureOf(port, type)
            storage.formats[structure].assert().describedAs(structure).isEqualTo(FakeStore.FORMAT)
            storage.formats[structure] = FakeStore.FORMAT + 1
            return LaterFormat.of(structure) { storage.formats[structure] = FakeStore.FORMAT }
        }

        /** Whether every structure is in its own format, as each case leaves them. */
        fun restored(): Boolean = storage.formats.values.all { it == FakeStore.FORMAT }
    }

    private fun kit(flaw: Flaw = Flaw.NONE, forgetful: Boolean = false): Kit = object : Kit(flaw, forgetful) {}

    private val durability: Map<String, (StoreTck.Durability) -> Unit> = mapOf(
        "log" to { it.`a log keeps its streams, voids and creation claims for another store, its own open or closed`() },
        "snapshots" to { it.`snapshots are kept for another store, their own open or closed`() },
        "timers" to { it.`timers are kept for another store, their own open or closed`() },
        "checkpoints" to { it.`checkpoints are kept for another store, their own open or closed`() },
        "leases" to { it.`leases are kept for another store, their own open or closed`() },
        "ledger" to { it.`parked aggregates are kept for another store, their own open or closed`() },
        "reservations" to { it.`reservations are kept for another store, their own open or closed`() },
    )

    private val formats: Map<String, (StoreTck.Formats) -> Unit> = mapOf(
        "log" to { it.`a log in a later format is refused under every ddl`() },
        "snapshots" to { it.`snapshots in a later format are refused under every ddl`() },
        "timers" to { it.`timers in a later format are refused under every ddl`() },
        "checkpoints" to { it.`checkpoints in a later format are refused under every ddl`() },
        "leases" to { it.`leases in a later format are refused under every ddl`() },
        "ledger" to { it.`a ledger in a later format is refused under every ddl`() },
        "reservations" to { it.`reservations in a later format are refused under every ddl`() },
    )

    private val sinceStart: Map<String, (StoreTck.Formats) -> Unit> = mapOf(
        "log" to { it.`a partition is not read on over a type's log another node made in a later format since the start`() },
        "timers" to {
            it.`the due and parked reads refuse a type's timers another node made in a later format since the start`()
        },
    )

    @TestFactory
    fun `a store whose data outlives it should pass the durability cases`(): List<DynamicTest> =
        durability.map { (port, case) -> dynamicTest(port) { case(kit().Durability()) } }

    @TestFactory
    fun `a store that says it is durable and keeps its data in the instance should fail them`(): List<DynamicTest> =
        durability.map { (port, case) ->
            dynamicTest(port) { assertThrows<Throwable> { case(kit(forgetful = true).Durability()) }.isAFinding() }
        }

    @TestFactory
    fun `a store that writes only as it closes should fail them`(): List<DynamicTest> =
        durability.map { (port, case) ->
            dynamicTest(port) { assertThrows<Throwable> { case(kit(Flaw.FLUSHES_ON_CLOSE).Durability()) }.isAFinding() }
        }

    @TestFactory
    fun `a store that checks its formats should pass the format cases, each structure restored`(): List<DynamicTest> =
        (formats + sinceStart.mapKeys { "${it.key} since the start" }).map { (port, case) ->
            dynamicTest(port) {
                val kit = kit()
                case(kit.Formats())
                kit.restored().assert().isTrue()
            }
        }

    @TestFactory
    fun `a store that reads any format under ddl none should fail them, each structure restored`(): List<DynamicTest> =
        failsTheFormatCasesUnder(Ddl.NONE, Flaw.READS_ANY_FORMAT_UNDER_NONE)

    @TestFactory
    fun `a store that validates no format under ddl validate should fail them`(): List<DynamicTest> =
        failsTheFormatCasesUnder(Ddl.VALIDATE, Flaw.VALIDATE_UNCHECKED)

    private fun failsTheFormatCasesUnder(ddl: Ddl, flaw: Flaw): List<DynamicTest> =
        (formats + sinceStart.mapKeys { "${it.key} since the start" }).map { (port, case) ->
            dynamicTest(port) {
                val kit = kit(flaw)
                assertThrows<AssertionError> { case(kit.Formats()) }.message.assert().contains("$ddl")
                kit.restored().assert().isTrue()
            }
        }

    @Test
    fun `a store whose appendAll looks at the first stream's type alone should fail the case of the log`() {
        assertThrows<AssertionError> { formats.getValue("log")(kit(Flaw.APPENDS_CHECK_THE_FIRST_ALONE).Formats()) }
            .message.assert().contains("appendAll")
    }

    @TestFactory
    fun `a store whose partition reads take any format should fail the cases of the log and the timers`():
        List<DynamicTest> = (sinceStart + formats.filterKeys(sinceStart::containsKey).mapKeys { "${it.key} at its start" })
        .map { (port, case) ->
            dynamicTest(port) {
                assertThrows<AssertionError> { case(kit(Flaw.READS_PARTITIONS_UNCHECKED).Formats()) }
            }
        }

    @Test
    fun `a store that refuses a later format once and then reads it should fail`() {
        assertThrows<AssertionError> { formats.getValue("log")(kit(Flaw.REFUSES_ONCE).Formats()) }
    }

    @Test
    fun `a store that records its logs' aggregate types should pass, and one answering only opened contexts should fail`() {
        kit().`a store that records its logs' aggregate types should answer every type written to it`()
        assertThrows<AssertionError> {
            kit(Flaw.TYPES_OF_OPENED_ONLY)
                .`a store that records its logs' aggregate types should answer every type written to it`()
        }
    }

    @Test
    fun `a store that finds an aggregate outside a tenant should pass, and one that heeds no tenant or void should fail`() {
        kit().`a store that can say what its logs hold should find an aggregate of a type outside a tenant`()
        for (flaw in listOf(Flaw.OUTSIDE_IN_ANY_TENANT, Flaw.OUTSIDE_COUNTS_VOIDS)) {
            assertThrows<AssertionError>(flaw.name) {
                kit(
                    flaw
                ).`a store that can say what its logs hold should find an aggregate of a type outside a tenant`()
            }
        }
    }

    /** A case that skipped is no finding: it would pass for any store. */
    private fun Throwable.isAFinding() {
        this.assert().isNotInstanceOf(TestAbortedException::class.java)
    }
}
