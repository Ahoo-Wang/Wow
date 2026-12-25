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

package me.ahoo.wow.kernel

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.test.runTest
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateRef
import me.ahoo.wow.api.aggregate.Creation
import me.ahoo.wow.api.decide.Command
import me.ahoo.wow.api.decide.Decision
import me.ahoo.wow.kernel.memory.InMemoryEventLog
import me.ahoo.wow.kernel.memory.InMemorySnapshotStore
import me.ahoo.wow.spi.json.WowJson
import me.ahoo.wow.spi.log.EventLog
import me.ahoo.wow.spi.log.EventRecord
import me.ahoo.wow.spi.log.EventStreamRecord
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import tools.jackson.core.JacksonException
import tools.jackson.databind.JsonNode
import java.math.BigDecimal

/**
 * A decimal of negative scale (`1E+3`) is decided on alike whether the state is the one its commit cached, one replayed
 * from a log that gives numbers back as PostgreSQL `jsonb` does (`1000`), or one loaded from a snapshot stored so
 * (#10418): `BigDecimal.equals` tells the two scales apart, and so may a decide function.
 */
class NegativeScaleTest {
    @JvmInline
    value class Money(val amount: BigDecimal)

    data class Line(val price: BigDecimal)

    /** A decimal at each place JSON may hold one. */
    data class Amounts(
        val price: BigDecimal,
        val discount: BigDecimal? = null,
        val money: Money = Money(price),
        val maybe: Money? = Money(price),
        val lines: List<Line> = listOf(Line(price)),
        val rates: Map<String, BigDecimal> = mapOf("vat" to price),
        val number: Number = price,
        val anything: Any? = mapOf("deep" to listOf(price)),
        val boxed: Pair<String, BigDecimal> = "pair" to price,
    )

    data class Open(val amounts: Amounts)
    data class Opened(val amounts: Amounts)
    data class Add(val amount: BigDecimal)
    data class Added(val amount: BigDecimal)
    class Judge
    data class Judged(val seen: List<String>)

    class Account {
        var amounts: Amounts? = null
        var total: BigDecimal = BigDecimal.ZERO

        /** What a sourcing function read of its commit, a decimal within an untyped value. */
        var committed: List<Any?> = emptyList()
    }

    private val model = aggregate<Account>("bank", "account") {
        initial { Account() }
        decide<Open>(Creation.REQUIRED) { _, command -> Decision.events(Opened(command.amounts)) }
        decide<Add> { _, command -> Decision.events(Added(command.amount)) }
        // Everything a decide function can tell of the decimals of its state: their digits, scales and classes.
        decide<Judge> { state, _ -> Decision.events(Judged(state.told())) }
        evolve<Opened> { event, commit ->
            amounts = event.amounts
            committed = commit.events.map { (it.body as Opened).amounts.price }
        }
        // Computed, not read: a sum that strips its zeros has a negative scale, whatever form its event came in.
        evolve<Added> { total = total.add(it.amount).stripTrailingZeros() }
        evolve<Judged> { }
    }

    private fun Account.told(): List<String> = buildList {
        amounts?.let {
            add("price ${it.price}")
            add("discount ${it.discount}")
            add("money ${it.money.amount}")
            add("maybe ${it.maybe?.amount}")
            add("lines ${it.lines}")
            add("rates ${it.rates}")
            add("number ${it.number} ${it.number.javaClass.simpleName}")
            val deep = ((it.anything as Map<*, *>)["deep"] as List<*>).single()
            add("anything $deep ${deep?.javaClass?.simpleName}")
            add("boxed ${it.boxed}")
        }
        add("total $total")
        add("committed $committed")
    }

    private class MapCache : StateCache {
        private val states = HashMap<AggregateRef, CachedState>()

        override fun take(ref: AggregateRef): CachedState? = states.remove(ref)

        override fun put(ref: AggregateRef, state: CachedState) {
            states[ref] = state
        }
    }

    /** A log whose events come back as PostgreSQL gives a `jsonb` column back: every number as its plain digits. */
    private class JsonbLog(private val delegate: EventLog = InMemoryEventLog()) : EventLog by delegate {
        override fun read(ref: AggregateRef, fromVersion: Int, toVersion: Int): Flow<EventStreamRecord> =
            delegate.read(ref, fromVersion, toVersion).map { stream ->
                stream.copyWith(events = stream.events.map { EventRecord(it.name, it.revision, jsonb(it.body)) })
            }
    }

    private val codec = EventCodec()
    private val log = JsonbLog()
    private val snapshots = InMemorySnapshotStore()
    private val ref = model.type.ref("t", "a-1")
    private val caching = Kernel(log, codec, states = MapCache())
    private val replaying = Kernel(log, codec)
    private val loading = Kernel(log, codec, snapshots = snapshots)
    private var sequence = 0

    private suspend fun send(kernel: Kernel, body: Any): CommandOutcome.Committed =
        kernel.execute(model, Command("c-${++sequence}", "r-$sequence", ref, body)) as CommandOutcome.Committed

    private suspend fun judge(kernel: Kernel): List<String> =
        (codec.decode(model, send(kernel, Judge()).stream.events.single()) as Judged).seen

    /** Stores the state [committed] left as a snapshot, its text as `jsonb` gives it back. */
    private suspend fun snapshot(committed: CommandOutcome.Committed) {
        val first = log.read(ref).toList().first()
        val snapshot = codec.snapshotOf(
            model,
            ref,
            committed.state as Account,
            committed.stream.version,
            committed.stream.scope,
            first.commitTime,
            committed.stream.commitTime,
        )
        snapshots.save(snapshot.copyWith(state = jsonb(snapshot.state)))
    }

    /** What a decision sees of the state [committed] left: cached, replayed and loaded from its snapshot. */
    private suspend fun seen(committed: CommandOutcome.Committed): Triple<List<String>, List<String>, List<String>> {
        snapshot(committed)
        return Triple(judge(caching), judge(replaying), judge(loading))
    }

    @Test
    fun `an event's decimal of negative scale should be decided on alike, cached, replayed and loaded`() = runTest {
        val (cached, replayed, loaded) = seen(send(caching, Open(Amounts(BigDecimal("1E+3")))))
        cached.assert().isEqualTo(replayed)
        loaded.assert().isEqualTo(replayed)
        cached.first().assert().isEqualTo("price 1000")
    }

    @Test
    fun `a decimal of negative scale an evolve computes should be decided on alike`() = runTest {
        send(caching, Open(Amounts(BigDecimal("2.50"))))
        val (cached, replayed, loaded) = seen(send(caching, Add(BigDecimal("1000.00"))))
        cached.assert().contains("total 1000")
        cached.assert().isEqualTo(replayed)
        loaded.assert().isEqualTo(replayed)
        // Every other scale is kept: this one is a price's, whose zeros are part of it.
        cached.assert().contains("price 2.50")
    }

    @Test
    fun `a command's JSON should read a decimal of negative scale as its integer`() {
        val body = """{"amounts":{"price":1e3,"discount":-2.5e2,"money":1E+3,"maybe":1e3,"lines":[{"price":1e3}],""" +
            """"rates":{"vat":1e3},"number":1e3,"anything":{"deep":[1e3]},"boxed":{"first":"pair","second":1e3}}}"""
        WowJson.mapper.readValue(body, Open::class.java).assert().isEqualTo(
            Open(
                Amounts(
                    BigDecimal("1000"),
                    BigDecimal("-250"),
                    number = 1000,
                    anything = mapOf("deep" to listOf(1000)),
                ),
            ),
        )
    }

    @Test
    fun `a batch's later member should be decided on the state its own replay gives`() = runTest {
        send(caching, Open(Amounts(BigDecimal("1E+3"))))
        val states = ArrayList<Account>()
        val batch = listOf(Add(BigDecimal("1E+3")), Judge(), Add(BigDecimal("7E+3")), Judge()).map {
            QueuedCommand(Command("c-${++sequence}", "r-$sequence", ref, it))
        }
        val outcomes = caching.executeBatch(model, batch) { _, after -> states += after.state as Account }
        val judged = outcomes.filterIsInstance<BatchOutcome.Done>().map { it.outcome }
            .filterIsInstance<CommandOutcome.Committed>().filter { it.stream.commandType.endsWith("Judge") }
            .map { (codec.decode(model, it.stream.events.single()) as Judged).seen }
        judged.map { seen -> seen.single { it.startsWith("total") } }.assert()
            .containsExactly("total 1000", "total 8000")
        judged.last().assert().isEqualTo(judge(replaying))
    }

    @Test
    fun `the log should hold a decimal of negative scale as its digits`() = runTest {
        val committed = send(caching, Open(Amounts(BigDecimal("1E+3"))))
        committed.stream.events.single().body.assert().contains("\"price\":1000,").doesNotContain("E+")
    }

    @Test
    fun `an exponent past the digits a store holds should be refused, nothing appended`() = runTest {
        send(caching, Open(Amounts(BigDecimal("2.50"))))
        for (huge in listOf(BigDecimal("1E+200000"), BigDecimal("1E+1000000000"), BigDecimal("1E+2147483647"))) {
            assertThrows<JacksonException> { send(caching, Add(huge)) }
        }
        log.read(ref).toList().size.assert().isEqualTo(1)
        judge(replaying).assert().contains("total 0")
    }

    @Test
    fun `a state whose sourcing computes an exponent past the digits a store holds should still commit`() = runTest {
        val power = aggregate<Account>("bank", "power") {
            initial { Account() }
            decide<Add>(Creation.ALLOWED) { _, command -> Decision.events(Added(command.amount)) }
            decide<Judge> { state, _ -> Decision.events(Judged(listOf(state.total.scale().toString()))) }
            evolve<Added> { total = it.amount.scaleByPowerOfTen(1_000_000_000) }
            evolve<Judged> { }
        }
        val at = power.type.ref("t", "p-1")
        val kernel = Kernel(log, codec, states = MapCache())
        kernel.execute(power, Command("p-1", "p-1", at, Add(BigDecimal.ONE)))
            .assert().isInstanceOf(CommandOutcome.Committed::class.java)
        // No snapshot can hold it, so the state is always one evolved, and every node evolves the same.
        for ((index, node) in listOf(kernel, replaying).withIndex()) {
            val judged = node.execute(power, Command("j-$index", "j-$index", at, Judge())) as CommandOutcome.Committed
            (codec.decode(power, judged.stream.events.single()) as Judged).seen.single().assert()
                .isEqualTo("-1000000000")
        }
    }

    private companion object {
        /** [text] with each number of negative scale as the digits PostgreSQL's `jsonb` gives back for it. */
        fun jsonb(text: String): String = plain(WowJson.mapper.readTree(text))

        private fun plain(node: JsonNode): String = when {
            node.isObject -> node.properties().joinToString(",", "{", "}") { (name, value) ->
                WowJson.mapper.writeValueAsString(name) + ":" + plain(value)
            }

            node.isArray -> node.values().joinToString(",", "[", "]") { plain(it) }
            node.isNumber -> node.decimalValue().toPlainString()
            else -> node.toString()
        }
    }
}
