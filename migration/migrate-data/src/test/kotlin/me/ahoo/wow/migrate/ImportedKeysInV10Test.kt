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

package me.ahoo.wow.migrate

import kotlinx.coroutines.test.runTest
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateRef
import me.ahoo.wow.api.aggregate.Creation
import me.ahoo.wow.api.decide.Command
import me.ahoo.wow.api.decide.Decision
import me.ahoo.wow.api.decide.ReservationTenancy
import me.ahoo.wow.kernel.CommandOutcome
import me.ahoo.wow.kernel.Kernel
import me.ahoo.wow.kernel.aggregate
import me.ahoo.wow.kernel.memory.InMemoryEventLog
import me.ahoo.wow.kernel.memory.InMemoryReservationStore
import me.ahoo.wow.migrate.example.NineXExample
import me.ahoo.wow.spi.json.WowJson
import me.ahoo.wow.spi.reservation.ReservationRow
import me.ahoo.wow.spi.reservation.ReservationRows
import me.ahoo.wow.spi.reservation.ReservationScope
import org.junit.jupiter.api.Test

/**
 * The keys of a 9.x service as its V10 service meets them: 9.x named the owner in a field of the prepared value
 * (`ownerId`), prepared one kind of key across tenants (`SYSTEM`), and V10 calls both namespaces by another name.
 */
class ImportedKeysInV10Test {
    data class Renumber(val no: String, val code: String)
    data class Drop(val no: String, val code: String)
    data class Changed(val no: String)

    class Order

    private val type = NineXExample.orderModel.type

    private val model = aggregate<Order>(type.context, type.name) {
        initial { Order() }
        decideSuspending<Renumber>(Creation.ALLOWED) { _, body ->
            when {
                !reserve(NUMBERS, body.no) -> Decision.reject("no.taken", body.no)
                !reserve(CODES, body.code, ReservationTenancy.SYSTEM) -> Decision.reject("code.taken", body.code)
                else -> Decision.events(Changed(body.no))
            }
        }
        decideSuspending<Drop> { _, body ->
            release(NUMBERS, body.no)
            release(CODES, body.code, ReservationTenancy.SYSTEM)
            Decision.events(Changed(body.no))
        }
        evolve<Changed> { }
    }

    private val order = NineXAggregate("example-service", "order")
    private val created = NineXExample.stream("order-stream-v1.json")
    private val owner = type.ref(created.aggregateId.tenantId, created.aggregateId.id)
    private val events = InMemoryNineXEventSource(NineXExample.streams())
    private val keys = InMemoryNineXReservationSource(
        listOf(
            NineXPreparedKey("order_no", "NO-1", WowJson.mapper.readTree("""{"orderId":"${owner.id}"}"""), FOREVER),
            NineXPreparedKey("order_code", "C-1", WowJson.mapper.readTree("\"${owner.id}\""), FOREVER),
        ),
    )
    private val plan = MigrationPlan(
        NineXExample.map.copy(
            aggregates = NineXExample.map.aggregates.map {
                if (it.source() != order) {
                    it
                } else {
                    it.copy(
                        reservations = listOf(
                            ReservationMapping("order_no", NUMBERS, ownerId = "orderId"),
                            ReservationMapping("order_code", CODES, ReservationTenancy.SYSTEM),
                        ),
                    )
                }
            },
        ),
        NineXExample.manifest,
    )
    private val store = InMemoryReservationStore()
    private val imported = InMemoryImportedKeys()
    private val checkpoints = InMemoryCheckpointRepository(
        ImportCheckpoints.EMPTY.with(order, AggregateCheckpoint(startedAt = 0, completed = true)),
    )
    private val kernel = Kernel(InMemoryEventLog(partitions = 1), reservations = store)
    private var sequence = 0

    private suspend fun import() = listOf("order_no", "order_code").forEach {
        ReservationImporter(
            events,
            keys,
            plan,
            { store },
            { OneByOneReservationBatchOps(store) },
            checkpoints,
            ImportOptions(restart = true),
            {},
            {},
            { NOW },
            imported,
        ).importAll(it)
    }

    private suspend fun send(ref: AggregateRef, body: Any): CommandOutcome {
        val request = "r-${++sequence}"
        return kernel.execute(model, Command("c-$request", request, ref, body))
    }

    private fun CommandOutcome.code(): String = (this as CommandOutcome.Rejected).rejection.code

    private fun CommandOutcome.committed() = assert().isInstanceOf(CommandOutcome.Committed::class.java)

    private suspend fun row(scope: ReservationScope, key: String) =
        ReservationRows(store).read(scope, scope.digestOf(key))

    @Test
    fun `an imported key is its owner's in V10, refused to others, and free once its owner releases it`(): Unit =
        runTest {
            import()

            // The number is unique within the tenant, the code across tenants.
            send(type.ref(owner.tenantId, "o-2"), Renumber("NO-1", "C-2")).code().assert().endsWith("no.taken")
            send(type.ref("tenant-b", "o-3"), Renumber("NO-1", "C-1")).code().assert().endsWith("code.taken")
            send(owner, Renumber("NO-1", "C-1")).committed()

            send(owner, Drop("NO-1", "C-1")).committed()
            send(type.ref("tenant-b", "o-4"), Renumber("NO-1", "C-1")).committed()
        }

    @Test
    fun `a key 9x gave up stays V10's once its owner committed it there`(): Unit = runTest {
        import()
        val numbers = ReservationScope.of(type, owner.tenantId, NUMBERS)
        send(owner, Renumber("NO-1", "C-1")).committed()

        // The final restart releases what 9.x no longer confirms: the import's version 0, not the commit's hold.
        keys.remove("order_no", "NO-1")
        import()
        row(numbers, "NO-1")!!.holds.single().owner.assert().isEqualTo(owner)
        send(type.ref(owner.tenantId, "o-2"), Renumber("NO-1", "C-2")).code().assert().endsWith("no.taken")
        row(ReservationScope.of(type, ReservationScope.SYSTEM_TENANT, CODES), "C-1")!!.conf.assert()
            .isEqualTo(ReservationRow.Conf(owner, ReservationRow.IMPORTED))
    }

    private companion object {
        const val NUMBERS = "order.no"
        const val CODES = "order.code"
        const val NOW = 1_800_000_000_000L
        const val FOREVER = NineXPreparedKey.TTL_FOREVER
    }
}
