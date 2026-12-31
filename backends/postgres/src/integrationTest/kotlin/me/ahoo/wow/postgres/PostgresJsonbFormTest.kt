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

package me.ahoo.wow.postgres

import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateRef
import me.ahoo.wow.api.aggregate.Creation
import me.ahoo.wow.api.decide.Command
import me.ahoo.wow.api.decide.Decision
import me.ahoo.wow.kernel.CachedState
import me.ahoo.wow.kernel.CommandOutcome
import me.ahoo.wow.kernel.EventCodec
import me.ahoo.wow.kernel.Kernel
import me.ahoo.wow.kernel.StateCache
import me.ahoo.wow.kernel.aggregate
import me.ahoo.wow.spi.json.WowJson
import org.junit.jupiter.api.Test
import java.math.BigDecimal

/**
 * What PostgreSQL's `jsonb` changes in the JSON it stores (#10418), on a real server: it writes no exponent, so a
 * decimal of negative scale comes back as its integer, which every decision must see alike; and it keeps an object's
 * keys in an order of its own, which Wow declares and the test DSL imitates.
 */
class PostgresJsonbFormTest {
    data class Open(val price: BigDecimal, val anything: Any?, val labels: Map<String, String>)
    data class Opened(val price: BigDecimal, val anything: Any?, val labels: Map<String, String>)
    data class Add(val amount: BigDecimal)
    data class Added(val amount: BigDecimal)
    class Judge
    data class Judged(val seen: List<String>)

    class Account {
        var price: BigDecimal? = null
        var anything: Any? = null
        var total: BigDecimal = BigDecimal.ZERO
        var labels: Map<String, String> = emptyMap()
    }

    private val model = aggregate<Account>(PostgresFixture.newContext("jsonb"), "account") {
        initial { Account() }
        decide<Open>(Creation.REQUIRED) { _, body -> Decision.events(Opened(body.price, body.anything, body.labels)) }
        decide<Add> { _, body -> Decision.events(Added(body.amount)) }
        decide<Judge> { state, _ ->
            val of = state.anything?.javaClass?.simpleName
            Decision.events(Judged(listOf("${state.price}", "${state.anything} $of", "${state.total}")))
        }
        evolve<Opened> {
            price = it.price
            anything = it.anything
            labels = it.labels
        }
        evolve<Added> { total = total.add(it.amount).stripTrailingZeros() }
        evolve<Judged> { }
    }

    private class MapCache : StateCache {
        private val states = HashMap<AggregateRef, CachedState>()

        override fun take(ref: AggregateRef): CachedState? = states.remove(ref)

        override fun put(ref: AggregateRef, state: CachedState) {
            states[ref] = state
        }
    }

    private val codec = EventCodec()
    private val log = PostgresFixture.log(1, model.type.context, listOf(model.type.name))
    private val snapshots = PostgresFixture.snapshotStore(model.type.context).also { it.createTable(model.type.name) }
    private val ref = model.type.ref("t", "a-1")
    private var sequence = 0

    private suspend fun send(kernel: Kernel, body: Any): CommandOutcome.Committed =
        kernel.execute(model, Command("c-${++sequence}", "r-$sequence", ref, body)) as CommandOutcome.Committed

    private suspend fun judge(kernel: Kernel): List<String> =
        (codec.decode(model, send(kernel, Judge()).stream.events.single()) as Judged).seen

    @Test
    fun `a decimal of negative scale should be decided on alike, cached, replayed and loaded from its snapshot`(): Unit =
        runBlocking {
            val body = """{"price":1e3,"anything":1e3,"labels":{}}"""
            val caching = Kernel(log, codec, states = MapCache())
            for (open in listOf(Open(BigDecimal("1E+3"), BigDecimal("1E+3"), emptyMap()), Add(BigDecimal("5E+3")))) {
                val committed = send(caching, open)
                val first = log.read(ref).toList().first()
                snapshots.save(
                    codec.snapshotOf(
                        model,
                        ref,
                        committed.state as Account,
                        committed.stream.version,
                        committed.stream.scope,
                        first.commitTime,
                        committed.stream.commitTime,
                        appendId = committed.stream.appendId,
                    ),
                )
                val cached = judge(caching)
                val replayed = judge(Kernel(log, codec))
                val loaded = judge(Kernel(log, codec, snapshots = snapshots))
                cached.assert().isEqualTo(replayed)
                loaded.assert().isEqualTo(replayed)
                cached.assert().containsExactly("1000", "1000 Integer", if (open is Open) "0" else "5000")
            }
            WowJson.mapper.readValue(body, Open::class.java).price.assert().isEqualTo(BigDecimal("1000"))
        }

    @Test
    fun `an object's keys should come back by their UTF-8 length, then their bytes`(): Unit = runBlocking {
        val written = StoredKeys.written.associateWith { it }
        PostgresFixture.dataSource.connection.use { connection ->
            connection.prepareStatement("SELECT ?::jsonb::text").use { statement ->
                statement.setString(1, WowJson.mapper.writeValueAsString(written))
                statement.executeQuery().use { rows ->
                    rows.next()
                    WowJson.mapper.readTree(rows.getString(1)).propertyNames().toList()
                        .assert().isEqualTo(StoredKeys.stored)
                }
            }
        }
        // So a map of an event is not read back in the order it was written in.
        send(Kernel(log, codec), Open(BigDecimal.ONE, null, written))
        val opened = codec.decode(model, log.read(ref).toList().first().events.single()) as Opened
        opened.labels.keys.toList().assert().isEqualTo(StoredKeys.stored)
        opened.labels.assert().isEqualTo(written)
    }

    /** Keys as written and as `jsonb` gives them back: `StoredFormTest` of the test DSL holds the same two lists. */
    private object StoredKeys {
        val written = listOf("zeta", "é", "b", "aa", "Z", "", "a", "中", "zz", "😀", "\uFFFD", "10", "9", "a b", "abc")
        val stored = listOf("", "9", "Z", "a", "b", "10", "aa", "zz", "é", "a b", "abc", "中", "\uFFFD", "zeta", "😀")
    }
}
