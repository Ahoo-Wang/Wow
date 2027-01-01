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

import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateRef
import me.ahoo.wow.api.aggregate.Creation
import me.ahoo.wow.api.aggregate.Ownership
import me.ahoo.wow.api.aggregate.Scope
import me.ahoo.wow.api.caller.Caller
import me.ahoo.wow.api.decide.Causation
import me.ahoo.wow.api.decide.Command
import me.ahoo.wow.api.decide.Decision
import me.ahoo.wow.api.result.ErrorInfo
import me.ahoo.wow.api.result.FrameworkCodes
import me.ahoo.wow.api.result.Violation
import me.ahoo.wow.kernel.memory.InMemoryEventLog
import me.ahoo.wow.spi.StorageUnavailableException
import me.ahoo.wow.spi.log.EventLog
import me.ahoo.wow.spi.log.ExecutionLease
import me.ahoo.wow.spi.log.RequestLookup
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import java.io.IOException
import java.util.concurrent.CopyOnWriteArrayList

/**
 * [RefusedCommand] in the kernel (#11185, #11059): every row of Section A, batch isolation, and id-less creation
 * voiding. Never loads state, never invokes a decider, and never appends events.
 */
class RefusedCommandTest {
    data class Reserve(val quantity: Int)
    data class Restock(val quantity: Int)
    data class Hold(val quantity: Int)
    data class Reserved(val quantity: Int)
    class ItemState {
        var reserved: Int = 0
    }

    private val decided = CopyOnWriteArrayList<String>()
    private val model = aggregate<ItemState>("stock", "item") {
        initial { ItemState() }
        decide<Reserve>(Creation.ALLOWED) { _, body ->
            decided += command.id
            if (body.quantity < 0) {
                Decision.reject("stock.item.negative", "Negative quantity.", listOf(Reserved(0)))
            } else {
                Decision.events(Reserved(body.quantity))
            }
        }
        decide<Restock>(Creation.ALLOWED) { _, body ->
            decided += command.id
            Decision.events(Reserved(body.quantity))
        }
        evolve<Reserved> { reserved += it.quantity }
    }

    private val ref = model.type.ref("acme", "i-1")
    private val root = Causation("root-1", "sales.order/acme/o-1@1")
    private val invalid = ErrorInfo(
        FrameworkCodes.COMMAND_INVALID,
        "stock.item.Reserve is invalid.",
        listOf(Violation.of("quantity", "Min", "Must be positive.")),
    )

    private fun refused(
        requestId: String = "r-1",
        target: AggregateRef = ref,
        type: String = "stock.item.Reserve",
        error: ErrorInfo = invalid,
        assigned: Boolean = false,
    ): Command<RefusedCommand> = Command(
        id = "c-ref-$requestId",
        requestId = requestId,
        ref = target,
        body = RefusedCommand(type, error),
        causation = root,
        assigned = assigned,
    )

    @Test
    fun `nothing found proves refusal with HELD or no lease, and returns Unknown under NOT_HELD`(): Unit =
        runBlocking {
            val log = InMemoryEventLog()
            val kernel = Kernel(log)

            // Routing.LOCAL (no lease in coroutine context) -> proven Rejected(refusal)
            val local = kernel.execute(model, refused("r-local"))
            local.assert().isInstanceOf(CommandOutcome.Rejected::class.java)
            (local as CommandOutcome.Rejected).rejection.code.assert().isEqualTo(FrameworkCodes.COMMAND_INVALID)
            local.duplicate.assert().isFalse()

            // HELD lease -> proven Rejected(refusal)
            val held = withContext(ExecutionLease.HELD) { kernel.execute(model, refused("r-held")) }
            held.assert().isInstanceOf(CommandOutcome.Rejected::class.java)
            (held as CommandOutcome.Rejected).rejection.code.assert().isEqualTo(FrameworkCodes.COMMAND_INVALID)

            // NOT_HELD lease -> Unknown (never proven without lease)
            val notHeld = withContext(ExecutionLease.NOT_HELD) { kernel.execute(model, refused("r-not-held")) }
            notHeld.assert().isInstanceOf(CommandOutcome.Unknown::class.java)
            (notHeld as CommandOutcome.Unknown).cause.assert().isInstanceOf(UnleasedRefusalException::class.java)

            // Nothing was decided or appended
            decided.assert().isEmpty()
            (log.head(0) == null).assert().isTrue()
        }

    @Test
    fun `committed same command returns duplicate, and committed rejection returns committed rejection`(): Unit =
        runBlocking {
            val log = InMemoryEventLog()
            val kernel = Kernel(log)

            // Committed normal stream -> AlreadyCommitted
            kernel.execute(model, Command("c-1", "r-1", ref, Reserve(2), causation = root))
            val dup = withContext(ExecutionLease.NOT_HELD) { kernel.execute(model, refused("r-1")) }
            dup.assert().isInstanceOf(CommandOutcome.AlreadyCommitted::class.java)
            (dup as CommandOutcome.AlreadyCommitted).stream.version.assert().isEqualTo(1)

            // Committed rejection with events -> Rejected(duplicate = true, existing rejection)
            kernel.execute(model, Command("c-2", "r-2", ref, Reserve(-1), causation = root))
            val committedRej = withContext(ExecutionLease.HELD) { kernel.execute(model, refused("r-2")) }
            committedRej.assert().isInstanceOf(CommandOutcome.Rejected::class.java)
            committedRej as CommandOutcome.Rejected
            committedRej.duplicate.assert().isTrue()
            committedRej.version.assert().isEqualTo(2)
            committedRej.rejection.code.assert().isEqualTo("stock.item.negative")

            // Exact same name for dropped command still returns AlreadyCommitted
            val dropped = aggregate<ItemState>("stock", "item") {
                initial { ItemState() }
                decide<Hold>(Creation.ALLOWED) { _, body -> Decision.events(Reserved(body.quantity)) }
                evolve<Reserved> { reserved += it.quantity }
            }
            val droppedDup = kernel.execute(dropped, refused("r-1", type = "stock.item.Reserve"))
            droppedDup.assert().isInstanceOf(CommandOutcome.AlreadyCommitted::class.java)
        }

    @Test
    fun `another command commit or void keeps the original refusal code`(): Unit = runBlocking {
        val log = InMemoryEventLog()
        val kernel = Kernel(log)

        // Another command committed under r-other
        kernel.execute(model, Command("c-other", "r-other", ref, Restock(5), causation = root))
        val other = kernel.execute(model, refused("r-other", type = "stock.item.Reserve"))
        other.assert().isInstanceOf(CommandOutcome.Rejected::class.java)
        other as CommandOutcome.Rejected
        other.duplicate.assert().isFalse()
        other.rejection.code.assert().isEqualTo(FrameworkCodes.COMMAND_INVALID)

        // Already voided -> keeps original refusal code (so @OnRejected(codes) still matches)
        log.voidRequest(ref, "r-voided", null)
        val voided = kernel.execute(model, refused("r-voided"))
        voided.assert().isInstanceOf(CommandOutcome.Rejected::class.java)
        voided as CommandOutcome.Rejected
        voided.duplicate.assert().isFalse()
        voided.rejection.code.assert().isEqualTo(FrameworkCodes.COMMAND_INVALID)

        // Existing commit that cannot be disclosed to the probe's caller answers Unknown, never replacing with refusal.
        val ownedModel = aggregate<ItemState>("stock", "owned") {
            ownership(Ownership.OWNER)
            initial { ItemState() }
            decide<Reserve>(Creation.ALLOWED) { _, body -> Decision.events(Reserved(body.quantity)) }
            evolve<Reserved> { reserved += it.quantity }
        }
        val ownedRef = ownedModel.type.ref("acme", "o-1")
        val bob = Caller.of("acme", Scope("bob"), "bob")
        val alice = Caller.of("acme", Scope("alice"), "alice")
        kernel.execute(
            ownedModel,
            Command("c-alice", "r-undisclosed", ownedRef, Reserve(2), scope = Scope("alice"), caller = alice),
        )
        val undisclosedProbe = Command(
            id = "c-probe-bob",
            requestId = "r-undisclosed",
            ref = ownedRef,
            body = RefusedCommand("stock.owned.Reserve", invalid),
            scope = Scope("bob"),
            caller = bob,
        )
        kernel.execute(ownedModel, undisclosedProbe).assert().isInstanceOf(CommandOutcome.Unknown::class.java)
    }

    @Test
    fun `undecidable command name and store failures answer Unknown or rethrow StorageUnavailableException`(): Unit =
        runBlocking {
            val base = InMemoryEventLog()
            Kernel(base).execute(model, Command("c-1", "r-1", ref, Reserve(1), causation = root))

            // Unknown sent command name differing from recorded known name -> Unknown
            val undecidable = Kernel(base).execute(model, refused("r-1", type = "stock.item.FutureName"))
            undecidable.assert().isInstanceOf(CommandOutcome.Unknown::class.java)

            // Non-fatal store error on lookup -> Unknown
            val failingLookup = object : EventLog by base {
                override suspend fun findByRequestId(ref: AggregateRef, requestId: String): RequestLookup =
                    throw IOException("boom")
            }
            Kernel(failingLookup).execute(model, refused("r-2"))
                .assert().isInstanceOf(CommandOutcome.Unknown::class.java)

            // StorageUnavailableException on lookup -> rethrown
            val unavailable = object : EventLog by base {
                override suspend fun findByRequestId(ref: AggregateRef, requestId: String): RequestLookup =
                    throw StorageUnavailableException("down")
            }
            assertThrows<StorageUnavailableException> {
                runBlocking { Kernel(unavailable).execute(model, refused("r-2")) }
            }
        }

    @Test
    fun `assigned creation voids the request without a lease, blocks later appends, and returns earlier winner`():
        Unit = runBlocking {
        val log = InMemoryEventLog()
        val kernel = Kernel(log)

        // Id-less creation refused under NOT_HELD -> voids the request and proves refusal
        val target = model.type.ref("acme", "gen-1")
        val voided = withContext(ExecutionLease.NOT_HELD) {
            kernel.execute(model, refused("r-create-1", target = target, assigned = true))
        }
        voided.assert().isInstanceOf(CommandOutcome.Rejected::class.java)
        (voided as CommandOutcome.Rejected).rejection.code.assert().isEqualTo(FrameworkCodes.COMMAND_INVALID)

        // A later attempt trying to commit under the same requestId on another id is answered voided!
        val late = kernel.execute(
            model,
            Command(
                "c-late",
                "r-create-1",
                model.type.ref("acme", "gen-2"),
                Reserve(1),
                causation = root,
                assigned = true,
            ),
        )
        late.assert().isInstanceOf(CommandOutcome.Rejected::class.java)
        (late as CommandOutcome.Rejected).rejection.code.assert().isEqualTo(FrameworkCodes.COMMAND_REQUEST_VOIDED)

        // If an earlier attempt already won on another aggregate id, voidRequest returns its stream -> AlreadyCommitted!
        val winnerRef = model.type.ref("acme", "gen-winner")
        kernel.execute(model, Command("c-win", "r-create-2", winnerRef, Reserve(3), causation = root, assigned = true))
        val afterWin = withContext(ExecutionLease.NOT_HELD) {
            kernel.execute(model, refused("r-create-2", target = model.type.ref("acme", "gen-other"), assigned = true))
        }
        afterWin.assert().isInstanceOf(CommandOutcome.AlreadyCommitted::class.java)
        (afterWin as CommandOutcome.AlreadyCommitted).stream.ref.assert().isEqualTo(winnerRef)

        // Voiding failures: non-fatal -> Unknown; StorageUnavailableException -> rethrown
        val failingVoid = object : EventLog by log {
            override suspend fun voidRequest(
                ref: AggregateRef,
                requestId: String,
                sourceAppendId: String?
            ): RequestLookup =
                throw IOException("void-io")
        }
        Kernel(failingVoid).execute(model, refused("r-void-err", target = target, assigned = true))
            .assert().isInstanceOf(CommandOutcome.Unknown::class.java)

        val unavailableVoid = object : EventLog by log {
            override suspend fun voidRequest(
                ref: AggregateRef,
                requestId: String,
                sourceAppendId: String?
            ): RequestLookup =
                throw StorageUnavailableException("void-down")
        }
        assertThrows<StorageUnavailableException> {
            runBlocking {
                Kernel(unavailableVoid).execute(model, refused("r-void-down", target = target, assigned = true))
            }
        }
    }

    @Test
    fun `executeBatch never joins RefusedCommand into a batch and runs it alone`(): Unit = runBlocking {
        val log = InMemoryEventLog()
        val kernel = Kernel(log)

        val first = QueuedCommand(Command("c-1", "r-1", ref, Reserve(1), causation = root))
        val second = QueuedCommand(refused("r-1"))
        val outcomes = kernel.executeBatch(model, listOf(first, second))
        outcomes.size.assert().isEqualTo(2)
        outcomes[0].assert().isInstanceOf(BatchOutcome.Done::class.java)
        outcomes[1].assert().isEqualTo(BatchOutcome.Again)

        // When RefusedCommand is first in the batch, it runs alone and settles as duplicate of r-1.
        val alone = kernel.executeBatch(model, listOf(second))
        val done = alone.single() as BatchOutcome.Done
        done.outcome.assert().isInstanceOf(CommandOutcome.AlreadyCommitted::class.java)
    }
}
