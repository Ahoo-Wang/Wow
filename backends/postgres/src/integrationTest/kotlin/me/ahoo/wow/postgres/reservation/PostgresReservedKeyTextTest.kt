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

package me.ahoo.wow.postgres.reservation

import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateRef
import me.ahoo.wow.api.aggregate.Creation
import me.ahoo.wow.api.decide.Command
import me.ahoo.wow.api.decide.Decision
import me.ahoo.wow.api.naming.NameRules
import me.ahoo.wow.api.result.Hop
import me.ahoo.wow.kernel.CommandOutcome
import me.ahoo.wow.kernel.Kernel
import me.ahoo.wow.kernel.KernelOptions
import me.ahoo.wow.kernel.aggregate
import me.ahoo.wow.postgres.PostgresFixture
import me.ahoo.wow.spi.reservation.ConfirmOutcome
import me.ahoo.wow.spi.reservation.ReservationScope
import me.ahoo.wow.spi.reservation.ReservationStore
import me.ahoo.wow.spi.wait.Origin
import me.ahoo.wow.spi.wait.WaitContext
import me.ahoo.wow.tck.MutableClock
import org.junit.jupiter.api.Test
import java.io.IOException
import java.util.UUID
import kotlin.time.Duration.Companion.seconds

/**
 * A reserved key's text is in no row of the database, the log's and the reservations' alike, whatever becomes of the
 * key: the log is never erased, so an address written there would stay for good.
 */
class PostgresReservedKeyTextTest {
    /** Reserves [key]; its events do not name it, as a service that keeps the address out of its events writes them. */
    data class Register(val key: String)
    data class Move(val from: String, val to: String)
    data class Changed(val note: String)

    class User

    /** The kernel's view of the store: its confirmations never happen while [crashing], as when the node crashed. */
    private class CrashBeforeConfirm(private val delegate: ReservationStore) : ReservationStore by delegate {
        var crashing = false

        override suspend fun confirm(
            scope: ReservationScope,
            digest: String,
            owner: AggregateRef,
            version: Int,
        ): ConfirmOutcome =
            if (crashing) throw IOException("crashed") else delegate.confirm(scope, digest, owner, version)
    }

    private val clock = MutableClock()
    private val context = PostgresFixture.newContext("canary")
    private val model = aggregate<User>(context, "user") {
        initial { User() }
        decideSuspending<Register>(Creation.ALLOWED) { _, body ->
            if (reserve(NAMES, body.key)) Decision.events(Changed("registered")) else Decision.reject("taken", "taken")
        }
        decideSuspending<Move> { _, body ->
            check(reserve(NAMES, body.to)) { "taken" }
            release(NAMES, body.from)
            Decision.events(Changed("moved"))
        }
        evolve<Changed> { }
    }
    private val reservations = CrashBeforeConfirm(
        PostgresReservationStore(PostgresFixture.dataSource, clock = clock),
    )
    private val kernel = Kernel(
        PostgresFixture.log(1, context, listOf("user")),
        reservations = reservations,
        options = KernelOptions(reservationTtl = TTL),
    )
    private val canary = "canary-${UUID.randomUUID()}@example.com"
    private var sequence = 0

    /** Executes [body] on [id], its caller waiting beyond the commit, so that its entry carries a transport. */
    private suspend fun execute(id: String, body: Any): CommandOutcome {
        val n = ++sequence
        val wait = WaitContext("$WAIT-$n", Origin("users", "node-1"), listOf(Hop.snapshot(context)), Long.MAX_VALUE)
        return kernel.execute(model, Command("c-$n", "r-$n", model.type.ref("t", id), body), wait)
    }

    /** Whether this row, as text, holds [text]: as it is, or in a `bytea` column, which prints its bytes as hex. */
    private fun String.holds(text: String): Boolean = text in this || text.toByteArray().toHexString() in this

    /** Every row of the tables of this test's context, as text. */
    private fun rows(): List<String> = PostgresFixture.dataSource.connection.use { connection ->
        connection.createStatement().use { statement ->
            val tables = statement.executeQuery("SELECT tablename FROM pg_tables WHERE schemaname = current_schema()")
                .use { rows -> buildList { while (rows.next()) add(rows.getString(1)) } }
                .filter { NameRules.storagePart(context) in it }
            tables.assert().anyMatch { it.startsWith("wow_log__") }.anyMatch { it.startsWith("wow_reservation__") }
            tables.flatMap { table ->
                statement.executeQuery("SELECT t::text FROM \"$table\" AS t")
                    .use { rows -> buildList { while (rows.next()) add(rows.getString(1)) } }
            }
        }
    }

    @Test
    fun `no stored row holds a reserved key's text`(): Unit = runBlocking {
        execute("u-1", Register(canary)).assert().isInstanceOf(CommandOutcome.Committed::class.java)
        execute(
            "u-1",
            Move(from = canary, to = "$canary-2")
        ).assert().isInstanceOf(CommandOutcome.Committed::class.java)
        // Reserved by an attempt that crashed before its confirmation, and asked for again once its hold expired.
        reservations.crashing = true
        execute("u-2", Register(canary)).assert().isInstanceOf(CommandOutcome.Committed::class.java)
        clock.advance(TTL)
        execute("u-3", Register(canary)).assert().isInstanceOf(CommandOutcome.Rejected::class.java)

        val rows = rows()
        // The three commits and the two keys held now are among them: four of them name the key by its digest.
        val digest = ReservationScope.of(model.type, "t", NAMES).digestOf(canary)
        rows.count { NAMES in it }.assert().isEqualTo(5)
        rows.count { digest in it }.assert().isEqualTo(4)
        // Each commit's transport is searched too, where the log held the keys' text before.
        rows.count { it.holds(WAIT) }.assert().isEqualTo(3)
        rows.filter { it.holds(canary) }.assert().isEmpty()
    }

    private companion object {
        const val NAMES = "user.email"
        const val WAIT = "wait-for"
        val TTL = 30.seconds
    }
}
