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

import com.fasterxml.jackson.annotation.JsonIgnore
import com.fasterxml.jackson.annotation.JsonProperty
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

    data class Side(val left: Side? = null, val right: Side? = null, val price: BigDecimal? = null)

    /** Members of one type each, the first of which holds no decimal of negative scale. */
    data class Twice(
        val net: Line,
        val gross: Line,
        val first: List<BigDecimal>,
        val second: List<BigDecimal>,
        val lines: List<Line>,
        val total: Line,
        val tree: Side,
    )

    data class Record(val price: BigDecimal)
    data class Recorded(val price: BigDecimal)

    /** What a sourcing function computes of [Recorded], each decimal of negative scale in a later member of its type. */
    class Ledger {
        var held: Twice? = null
    }

    /** A command as code builds it in process: what a request's body never holds, or its JSON does not give back. */
    class SetPrice(
        val price: BigDecimal,
        @param:JsonProperty(access = JsonProperty.Access.WRITE_ONLY) val pin: String? = null,
        @get:JsonIgnore val source: String? = null,
    ) {
        val label: String get() = "price $price"
    }

    /** Its secret is a decimal, which Wow's JSON writes nowhere but in a command's body. */
    data class SetLimit(@param:JsonProperty(access = JsonProperty.Access.WRITE_ONLY) val limit: BigDecimal)

    /** Nothing reads it back: its class gives no value for [by]. */
    class SetPriceBy(val price: BigDecimal, private val by: String) {
        fun told(): String = "$by $price"
    }

    data class PriceSet(val price: BigDecimal, val note: String)

    class Product {
        var price: BigDecimal = BigDecimal.ZERO
    }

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

    private val ledger = aggregate<Ledger>("bank", "ledger") {
        initial { Ledger() }
        decide<Record>(Creation.ALLOWED) { _, command -> Decision.events(Recorded(command.price)) }
        decide<Judge> { state, _ -> Decision.events(Judged(listOf(state.held.toString()))) }
        evolve<Recorded> {
            val clean = Line(it.price)
            val stripped = Line(it.price.stripTrailingZeros())
            held = Twice(
                net = clean,
                gross = stripped,
                first = emptyList(),
                second = listOf(stripped.price),
                lines = listOf(clean),
                total = stripped,
                tree = Side(left = Side(price = it.price), right = Side(right = Side(price = stripped.price))),
            )
        }
        evolve<Judged> { }
    }

    private val product = aggregate<Product>("bank", "product") {
        initial { Product() }
        // As a command function says "nothing changes": by `equals`, which tells `1E+3` from `1000`.
        decide<SetPrice>(Creation.ALLOWED) { state, command ->
            if (command.price == state.price) {
                Decision.NoOp
            } else {
                Decision.events(PriceSet(command.price, "${command.pin} ${command.source} ${command.label}"))
            }
        }
        decide<SetPriceBy>(Creation.ALLOWED) { _, command -> Decision.events(PriceSet(command.price, command.told())) }
        decide<SetLimit>(Creation.ALLOWED) { _, command ->
            Decision.events(PriceSet(command.limit, command.limit.toString()))
        }
        evolve<PriceSet> { price = it.price }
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
            appendId = committed.stream.appendId,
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

    @Test
    fun `a decimal in a later member of a type its state holds more than once should be decided on alike`() = runTest {
        val at = ledger.type.ref("t", "l-1")
        val committed = caching.execute(ledger, Command("l-1", "l-1", at, Record(BigDecimal("1000"))))
        val held = checkNotNull(((committed as CommandOutcome.Committed).state as Ledger).held)
        val thousand = Line(BigDecimal("1000"))
        held.gross.assert().isEqualTo(thousand)
        held.second.assert().containsExactly(thousand.price)
        held.total.assert().isEqualTo(thousand)
        held.tree.right?.right?.price.assert().isEqualTo(thousand.price)
        val seen = listOf(caching, replaying).mapIndexed { index, node ->
            val judged = node.execute(ledger, Command("j-$index", "j-$index", at, Judge())) as CommandOutcome.Committed
            (codec.decode(ledger, judged.stream.events.single()) as Judged).seen.single()
        }
        seen.distinct().assert().hasSize(1)
        seen.first().assert().doesNotContain("E+")
    }

    private suspend fun price(kernel: Kernel, body: Any): CommandOutcome =
        kernel.execute(product, Command("c-${++sequence}", "r-$sequence", product.type.ref("t", "p-1"), body))

    /** The one event [body] commits on a product of its own. */
    private suspend fun priced(body: Any): PriceSet {
        val at = product.type.ref("t", "p-${++sequence}")
        val committed = caching.execute(product, Command("c-$sequence", "r-$sequence", at, body))
        return codec.decode(product, (committed as CommandOutcome.Committed).stream.events.single()) as PriceSet
    }

    @Test
    fun `the same decimal of negative scale sent again should change nothing, cached, replayed and loaded`() = runTest {
        val first = price(caching, SetPrice(BigDecimal("1E+3"))) as CommandOutcome.Committed
        val stream = first.stream
        val snapshot = codec.snapshotOf(
            product,
            stream.ref,
            first.state as Product,
            stream.version,
            stream.scope,
            stream.commitTime,
            stream.commitTime,
            appendId = stream.appendId,
        )
        snapshots.save(snapshot.copyWith(state = jsonb(snapshot.state)))
        for (node in listOf(caching, replaying, loading)) {
            for (same in listOf("1E+3", "10E+2", "1000")) {
                price(node, SetPrice(BigDecimal(same))).assert().isEqualTo(CommandOutcome.Unchanged(1))
            }
        }
        log.read(stream.ref).toList().assert().hasSize(1)
    }

    @Test
    fun `a batch should decide a command's decimal of negative scale as its integer too`() = runTest {
        val batch = listOf("1E+3", "2E+3", "2000", "1E+3").map {
            QueuedCommand(
                Command("c-${++sequence}", "r-$sequence", product.type.ref("t", "p-1"), SetPrice(BigDecimal(it))),
            )
        }
        val outcomes = caching.executeBatch(product, batch).map { (it as? BatchOutcome.Done)?.outcome }
        // The third changes nothing, which ends the batch: its lane runs it again, and the one after it.
        outcomes.map { (it as? CommandOutcome.Committed)?.stream?.version }.assert().containsExactly(1, 2, null, null)
        price(caching, batch[2].command.body).assert().isEqualTo(CommandOutcome.Unchanged(2))
    }

    @Test
    fun `a command read back should keep its write-only value, and its computed ones be computed again`() = runTest {
        priced(SetPrice(BigDecimal("1E+3"), pin = "1234")).note.assert().isEqualTo("1234 null price 1000")
        priced(SetLimit(BigDecimal("1E+3"))).note.assert().isEqualTo("1000")
    }

    @Test
    fun `a command its JSON does not give back whole should be decided as it was built`() = runTest {
        // What its class ignores stays with the command where it was built (reference/json-values.md).
        priced(SetPrice(BigDecimal("1E+3"), source = "import")).note.assert().isEqualTo("null import price 1E+3")
        priced(SetPriceBy(BigDecimal("1E+3"), "alice")).note.assert().isEqualTo("alice 1E+3")
        // Its events are settled all the same: the state and the log hold the integer.
        priced(SetPriceBy(BigDecimal("1E+3"), "alice")).price.assert().isEqualTo(BigDecimal("1000"))
    }

    @Test
    fun `a command that holds no decimal of negative scale should be decided as the object it is`() {
        for (body in listOf(SetPrice(BigDecimal("1000"), source = "import"), SetPrice(BigDecimal("2.50")), Judge())) {
            val command = Command("c", "r", ref, body)
            codec.settledCommand(command).assert().isSameAs(command)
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
