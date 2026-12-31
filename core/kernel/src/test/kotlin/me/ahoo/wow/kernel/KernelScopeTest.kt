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
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.test.runTest
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateRef
import me.ahoo.wow.api.aggregate.Creation
import me.ahoo.wow.api.aggregate.Ownership
import me.ahoo.wow.api.aggregate.Scope
import me.ahoo.wow.api.caller.Caller
import me.ahoo.wow.api.decide.Causation
import me.ahoo.wow.api.decide.Command
import me.ahoo.wow.api.decide.Decision
import me.ahoo.wow.api.lifecycle.DeleteAggregate
import me.ahoo.wow.api.lifecycle.OwnerTransferred
import me.ahoo.wow.api.lifecycle.RestoreAggregate
import me.ahoo.wow.api.lifecycle.TransferOwner
import me.ahoo.wow.api.lifecycle.TransferSpace
import me.ahoo.wow.api.result.FrameworkCodes
import me.ahoo.wow.kernel.memory.InMemoryEventLog
import me.ahoo.wow.kernel.memory.InMemorySnapshotStore
import me.ahoo.wow.spi.StorageUnavailableException
import me.ahoo.wow.spi.log.EventLog
import me.ahoo.wow.spi.log.EventStreamRecord
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows

/**
 * The kernel's scope guard (decision D94), the default rule ([me.ahoo.wow.api.access.ScopeAccess]): an existing
 * aggregate takes commands from its own scope only, and is out of the reach of any other, as if it did not exist.
 */
class KernelScopeTest {
    private val codec = EventCodec()
    private val log = InMemoryEventLog()
    private val ref = cartModel.type.ref("tenant", "cart-1")
    private val owned = Scope("alice", "space-a")
    private var sequence = 0

    /** No state cache, so every command loads the aggregate's scope from the log (or the snapshot). */
    private val kernel = Kernel(log, codec)

    private suspend fun send(
        body: Any,
        scope: Scope,
        requestId: String? = null,
        expectedVersion: Int? = null,
        kernel: Kernel = this.kernel,
        caller: Caller? = null,
    ): CommandOutcome {
        sequence++
        val command = Command(
            "c-$sequence",
            requestId ?: "r-$sequence",
            ref,
            body,
            expectedVersion,
            scope = scope,
            caller = caller,
        )
        return kernel.execute(cartModel, command)
    }

    private suspend fun created(scope: Scope = owned): CommandOutcome.Committed =
        send(CreateCart("ahoo"), scope, requestId = "create").committed()

    private fun CommandOutcome.committed(): CommandOutcome.Committed = this as CommandOutcome.Committed

    private fun CommandOutcome.rejection(): String = (this as CommandOutcome.Rejected).rejection.code

    private suspend fun versions(): List<Int> = log.read(ref).toList().map { it.version }

    @Test
    fun `a command of another owner is answered as one of an aggregate that does not exist`(): Unit = runTest {
        val missing = send(AddItem("apple", 1), owned) as CommandOutcome.Rejected
        created()
        val refused = send(AddItem("apple", 1), Scope("bob", "space-a")) as CommandOutcome.Rejected
        refused.rejection.assert().isEqualTo(missing.rejection)
        refused.rejection.code.assert().isEqualTo(FrameworkCodes.AGGREGATE_NOT_FOUND)
        send(AddItem("apple", 1), Scope("bob", null)).rejection().assert().isEqualTo(FrameworkCodes.AGGREGATE_NOT_FOUND)
        versions().assert().containsExactly(1)
    }

    @Test
    fun `a command of another space is answered as one of an aggregate that does not exist`(): Unit = runTest {
        created()
        send(
            AddItem("apple", 1),
            Scope("alice", "space-b")
        ).rejection().assert().isEqualTo(FrameworkCodes.AGGREGATE_NOT_FOUND)
        send(
            AddItem("apple", 1),
            Scope(null, "space-b")
        ).rejection().assert().isEqualTo(FrameworkCodes.AGGREGATE_NOT_FOUND)
        versions().assert().containsExactly(1)
    }

    @Test
    fun `a part the aggregate lacks keeps it out of the reach of a command that names it`(): Unit = runTest {
        created(Scope(ownerId = "alice"))
        send(
            AddItem("apple", 1),
            Scope("alice", "space-a")
        ).rejection().assert().isEqualTo(FrameworkCodes.AGGREGATE_NOT_FOUND)
        send(AddItem("apple", 1), Scope(ownerId = "alice")).committed()
    }

    @Test
    fun `the parts absent from a tenant-level caller's scope are not checked, nor an absent space of any`(): Unit =
        runTest {
            created()
            send(AddItem("apple", 1), Scope.NONE, caller = clerk).committed().stream.scope.assert().isEqualTo(owned)
            send(AddItem("pear", 1), Scope(ownerId = "alice")).committed()
            send(AddItem("plum", 1), Scope(spaceId = "space-a"), caller = clerk).rejection()
                .assert().isEqualTo("cart.full")
            send(AddItem("apple", 1), owned).committed().stream.version.assert().isEqualTo(4)
        }

    @Test
    fun `a caller with no owner that states no tenant level reaches what records no owner alone (#10304)`(): Unit =
        runTest {
            val guest = Caller.of("tenant", subject = "guest")
            created()
            // An owner's aggregate: out of its reach, as of a command without a caller, in any space.
            for (caller in listOf(guest, null)) {
                for (scope in listOf(Scope.NONE, Scope(spaceId = "space-a"))) {
                    send(AddItem("apple", 1), scope, caller = caller).rejection().assert()
                        .describedAs("$caller in $scope").isEqualTo(FrameworkCodes.AGGREGATE_NOT_FOUND)
                    send(CreateCart("ahoo"), scope, caller = caller).rejection().assert()
                        .describedAs("$caller in $scope").isEqualTo(FrameworkCodes.AGGREGATE_FORBIDDEN)
                }
            }
            // A service acting as itself and a caller that may act across scopes reach it, as an employee does.
            listOf(
                clerk,
                Caller.ofService("shipping", "tenant"),
                Caller.of("tenant", subject = "admin", crossScope = true),
            ).forEach { send(AddItem("apple", 1), Scope.NONE, caller = it).committed() }
            versions().assert().containsExactly(1, 2, 3, 4)
        }

    @Test
    fun `an aggregate created without an owner takes the commands of callers without one`(): Unit = runTest {
        val guest = Caller.of("tenant", subject = "guest")
        send(CreateCart("ahoo"), Scope(spaceId = "space-a"), caller = guest).committed()
            .stream.scope.assert().isEqualTo(Scope(spaceId = "space-a"))
        send(AddItem("apple", 1), Scope.NONE, caller = guest).committed()
        send(AddItem("pear", 1), Scope(spaceId = "space-a")).committed()
        send(AddItem("apple", 1), Scope(spaceId = "space-b"), caller = guest)
            .rejection().assert().isEqualTo(FrameworkCodes.AGGREGATE_NOT_FOUND)
        send(AddItem("apple", 1), Scope("alice"))
            .rejection().assert().isEqualTo(FrameworkCodes.AGGREGATE_NOT_FOUND)
    }

    @Test
    fun `creating gives the creating command's scope, and a creation out of reach is forbidden`(): Unit = runTest {
        created().stream.scope.assert().isEqualTo(owned)
        // A creation tells whether the aggregate exists whatever it is answered: forbidden, not as if it did not exist.
        // The guard still comes first: another scope does not learn it is a duplicate creation.
        send(
            CreateCart("bob"),
            Scope("bob", "space-b")
        ).rejection().assert().isEqualTo(FrameworkCodes.AGGREGATE_FORBIDDEN)
        send(CreateCart("alice"), owned).rejection().assert().isEqualTo(FrameworkCodes.AGGREGATE_EXISTS)
    }

    @Test
    fun `the current owner transfers the owner, and the new one then holds the aggregate`(): Unit = runTest {
        created()
        send(
            TransferOwner("carol"),
            Scope("bob", "space-a")
        ).rejection().assert().isEqualTo(FrameworkCodes.AGGREGATE_NOT_FOUND)
        send(TransferOwner("bob"), owned).committed().stream.scope.assert().isEqualTo(Scope("bob", "space-a"))

        send(AddItem("apple", 1), owned).rejection().assert().isEqualTo(FrameworkCodes.AGGREGATE_NOT_FOUND)
        send(TransferOwner("alice"), owned).rejection().assert().isEqualTo(FrameworkCodes.AGGREGATE_NOT_FOUND)
        send(AddItem("apple", 1), Scope("bob", "space-a")).committed().stream.scope
            .assert().isEqualTo(Scope("bob", "space-a"))
    }

    @Test
    fun `a member of the current space transfers the space, and the new space then holds the aggregate`(): Unit =
        runTest {
            created()
            send(TransferSpace("space-c"), Scope("alice", "space-b"))
                .rejection().assert().isEqualTo(FrameworkCodes.AGGREGATE_NOT_FOUND)
            send(TransferSpace("space-b"), owned).committed().stream.scope
                .assert().isEqualTo(Scope("alice", "space-b"))
            send(AddItem("apple", 1), owned).rejection().assert().isEqualTo(FrameworkCodes.AGGREGATE_NOT_FOUND)
            send(AddItem("apple", 1), Scope("alice", "space-b")).committed()
        }

    @Test
    fun `a transfer by a tenant-level caller is not guarded, and one that names no caller is`(): Unit = runTest {
        created()
        send(TransferOwner("bob"), Scope.NONE).rejection().assert().isEqualTo(FrameworkCodes.AGGREGATE_NOT_FOUND)
        send(TransferOwner("bob"), Scope.NONE, caller = clerk).committed().stream.scope
            .assert().isEqualTo(Scope("bob", "space-a"))
    }

    @Test
    fun `the guard comes after existence and before the deleted mark and the version`(): Unit = runTest {
        val stranger = Scope("bob", "space-b")
        send(AddItem("apple", 1), stranger).rejection().assert().isEqualTo(FrameworkCodes.AGGREGATE_NOT_FOUND)
        created()
        send(AddItem("apple", 1), stranger, expectedVersion = 7)
            .rejection().assert().isEqualTo(FrameworkCodes.AGGREGATE_NOT_FOUND)
        send(AddItem("apple", 1), owned, expectedVersion = 7)
            .rejection().assert().isEqualTo(FrameworkCodes.AGGREGATE_VERSION_MISMATCH)
        send(DeleteAggregate(), owned).committed()
        send(AddItem("apple", 1), stranger).rejection().assert().isEqualTo(FrameworkCodes.AGGREGATE_NOT_FOUND)
        send(RestoreAggregate(), stranger).rejection().assert().isEqualTo(FrameworkCodes.AGGREGATE_NOT_FOUND)
        send(AddItem("apple", 1), owned).rejection().assert().isEqualTo(FrameworkCodes.AGGREGATE_DELETED)
        send(RestoreAggregate(), owned).committed()
        versions().assert().containsExactly(1, 2, 3)
    }

    @Test
    fun `the guard reads the scope a snapshot restores`(): Unit = runTest {
        created()
        send(TransferOwner("bob"), owned)
        val snapshots = InMemorySnapshotStore()
        val head = kernel.stateAt(cartModel, ref, 2)!!
        snapshots.save(
            codec.snapshotOf(
                cartModel,
                ref,
                head.state as CartState,
                2,
                head.scope,
                0,
                0,
                appendId = log.appendIdAt(ref, 2),
            ),
        )
        val fromSnapshot = Kernel(log, codec, snapshots = snapshots)
        val refused = send(AddItem("apple", 1), owned, kernel = fromSnapshot)
        refused.rejection().assert().isEqualTo(FrameworkCodes.AGGREGATE_NOT_FOUND)
        send(AddItem("apple", 1), Scope("bob", "space-a"), kernel = fromSnapshot).committed()
    }

    @Test
    fun `a duplicate is answered within its scope, and as if nothing existed outside it`(): Unit = runTest {
        val creation = created()
        send(CreateCart("ahoo"), owned, requestId = "create").assert()
            .isEqualTo(CommandOutcome.AlreadyCommitted(creation.stream))
        send(CreateCart("ahoo"), Scope.NONE, requestId = "create", caller = clerk).assert()
            .isEqualTo(CommandOutcome.AlreadyCommitted(creation.stream))
        send(CreateCart("ahoo"), Scope.NONE, requestId = "create")
            .rejection().assert().isEqualTo(FrameworkCodes.AGGREGATE_NOT_FOUND)
        send(CreateCart("ahoo"), Scope("bob", "space-a"), requestId = "create")
            .rejection().assert().isEqualTo(FrameworkCodes.AGGREGATE_NOT_FOUND)
        // Outside the scope, the reuse by another command type is not told apart either.
        send(AddItem("apple", 1), Scope("bob", "space-a"), requestId = "create")
            .rejection().assert().isEqualTo(FrameworkCodes.AGGREGATE_NOT_FOUND)
        send(AddItem("apple", 1), owned, requestId = "create")
            .rejection().assert().isEqualTo(FrameworkCodes.COMMAND_REQUEST_ID_REUSED)
        versions().assert().containsExactly(1)
    }

    @Test
    fun `a retried transfer is answered though its caller no longer holds the aggregate`(): Unit = runTest {
        created()
        val owner = send(TransferOwner("bob"), owned, requestId = "to-bob").committed()
        send(TransferOwner("bob"), owned, requestId = "to-bob").assert()
            .isEqualTo(CommandOutcome.AlreadyCommitted(owner.stream))
        val space = send(TransferSpace("space-b"), Scope("bob", "space-a"), requestId = "to-b").committed()
        send(TransferSpace("space-b"), Scope("bob", "space-a"), requestId = "to-b").assert()
            .isEqualTo(CommandOutcome.AlreadyCommitted(space.stream))
        // The part the stream did not transfer is still checked.
        send(TransferOwner("bob"), Scope("alice", "space-x"), requestId = "to-bob")
            .rejection().assert().isEqualTo(FrameworkCodes.AGGREGATE_NOT_FOUND)
        send(TransferSpace("space-b"), Scope("carol", "space-a"), requestId = "to-b")
            .rejection().assert().isEqualTo(FrameworkCodes.AGGREGATE_NOT_FOUND)
        versions().assert().containsExactly(1, 2, 3)
    }

    /** The transferred part is checked on the aggregate as it was before the stream, whoever names the request id. */
    @Test
    fun `a transfer's request id sent by one who never held the aggregate learns nothing`(): Unit = runTest {
        created()
        send(TransferOwner("bob"), owned, requestId = "to-bob").committed()
        send(TransferSpace("space-b"), Scope("bob", "space-a"), requestId = "to-b").committed()
        listOf(
            // Another owner of the same space, and the owner the transfer gave it to, who did not send it.
            Scope("carol", "space-a") to "to-bob",
            Scope("bob", "space-a") to "to-bob",
            // The same owner in another space than the one it was moved out of.
            Scope("bob", "space-x") to "to-b",
            Scope("bob", "space-b") to "to-b",
        ).forEach { (scope, requestId) ->
            val body = if (requestId == "to-bob") TransferOwner("bob") else TransferSpace("space-b")
            send(body, scope, requestId).rejection().assert().describedAs("$scope $requestId")
                .isEqualTo(FrameworkCodes.AGGREGATE_NOT_FOUND)
            // Another command under the same request id learns no more.
            send(AddItem("apple", 1), scope, requestId).rejection().assert().describedAs("$scope $requestId")
                .isEqualTo(FrameworkCodes.AGGREGATE_NOT_FOUND)
        }
        // An employee, who reaches the whole tenant, is not checked on it.
        send(TransferOwner("bob"), Scope(spaceId = "space-a"), "to-bob", caller = clerk).assert()
            .isInstanceOf(CommandOutcome.AlreadyCommitted::class.java)
    }

    /** [log] whose read of the stream before the transfer, version 1 alone, is [served] instead; every load is whole. */
    private fun servingBefore(served: () -> Flow<EventStreamRecord>) = object : EventLog by log {
        override fun read(ref: AggregateRef, fromVersion: Int, toVersion: Int): Flow<EventStreamRecord> =
            if (fromVersion == 1 && toVersion == 1) served() else log.read(ref, fromVersion, toVersion)
    }

    /** What a transfer's retry is checked on is read from the log: a read that fails never answers a refusal. */
    @Test
    fun `a transfer's retry whose check cannot be read is unknown, and an unavailable store is thrown`(): Unit = runTest {
        created()
        send(TransferOwner("bob"), owned, requestId = "to-bob").committed()
        val unreadable = Kernel(servingBefore { flow { error("unreadable") } }, codec)
        send(TransferOwner("bob"), owned, "to-bob", kernel = unreadable).assert()
            .isInstanceOf(CommandOutcome.Unknown::class.java)
        val down = Kernel(servingBefore { flow { throw StorageUnavailableException("down") } }, codec)
        assertThrows<StorageUnavailableException> { send(TransferOwner("bob"), owned, "to-bob", kernel = down) }
        // A stream the log no longer holds leaves nothing to check the retry on: not answered, nor told to be missing.
        val missing = Kernel(servingBefore { emptyFlow() }, codec)
        send(TransferOwner("bob"), owned, "to-bob", kernel = missing).assert()
            .isInstanceOf(CommandOutcome.Unknown::class.java)
    }

    /** A creation may hand its aggregate over only within its creator's reach, which is then what its retry is checked on. */
    @Test
    fun `a creation that transfers its aggregate answers no one who does not reach it`(): Unit = runTest {
        val model = aggregate<CartState>("example", "gift") {
            initial { CartState(it.id) }
            decide<CreateCart>(Creation.REQUIRED) { _, command ->
                Decision.events(CartCreated(command.owner), OwnerTransferred("bob"))
            }
            evolve<CartCreated> { owner = it.owner }
        }
        val gift = model.type.ref("tenant", "gift-1")
        suspend fun create(scope: Scope, caller: Caller? = null): CommandOutcome = kernel.execute(
            model,
            Command("c-${sequence++}", "create", gift, CreateCart("ahoo"), scope = scope, caller = caller),
        )

        create(owned).rejection().assert().isEqualTo(FrameworkCodes.AGGREGATE_FORBIDDEN)
        // An employee, who acts as no owner, creates it for another; one who states no such reach does not.
        val shop = Scope(spaceId = "space-a")
        create(shop).rejection().assert().isEqualTo(FrameworkCodes.AGGREGATE_FORBIDDEN)
        create(shop, clerk).committed().stream.scope.assert().isEqualTo(Scope("bob", "space-a"))
        create(shop, clerk).assert().isInstanceOf(CommandOutcome.AlreadyCommitted::class.java)
        listOf(Scope("mallory", "space-a"), Scope("bob", "space-x")).forEach { scope ->
            create(scope).rejection().assert().describedAs("$scope").isEqualTo(FrameworkCodes.AGGREGATE_NOT_FOUND)
        }
    }

    @Test
    fun `an aggregate of its tenant records no owner and checks none, but still its space`(): Unit = runTest {
        val model = aggregate<CartState>("example", "shelf") {
            ownership(Ownership.TENANT)
            initial { CartState(it.id) }
            decide<CreateCart>(Creation.REQUIRED) { _, command -> Decision.events(CartCreated(command.owner)) }
            decide<AddItem> { _, command -> Decision.events(ItemAdded(command.productId, command.quantity)) }
            evolve<CartCreated> { owner = it.owner }
            evolve<ItemAdded> { items[it.productId] = (items[it.productId] ?: 0) + it.quantity }
        }
        model.ownership.assert().isEqualTo(Ownership.TENANT)
        model.lifecycleCommands.assert().doesNotContain(TransferOwner::class.java)
        val shelf = model.type.ref("tenant", "shelf-1")
        suspend fun send(body: Any, scope: Scope, requestId: String): CommandOutcome =
            kernel.execute(model, Command("c-$requestId", requestId, shelf, body, scope = scope))

        val created = send(CreateCart("ahoo"), owned, "create") as CommandOutcome.Committed
        created.stream.scope.assert().isEqualTo(Scope(spaceId = "space-a"))
        (send(AddItem("apple", 1), Scope("bob", "space-a"), "bob") as CommandOutcome.Committed)
            .stream.scope.assert().isEqualTo(Scope(spaceId = "space-a"))
        (send(AddItem("apple", 1), Scope("bob", "space-b"), "elsewhere") as CommandOutcome.Rejected)
            .rejection.code.assert().isEqualTo(FrameworkCodes.AGGREGATE_NOT_FOUND)
        // A retry of the creation from another owner is answered: the owner is no part of the aggregate's scope.
        send(CreateCart("ahoo"), Scope("carol", "space-a"), "create")
            .assert().isInstanceOf(CommandOutcome.AlreadyCommitted::class.java)
        (send(TransferOwner("carol"), Scope.NONE, "transfer") as CommandOutcome.Rejected)
            .rejection.code.assert().isEqualTo(FrameworkCodes.COMMAND_UNHANDLED)
    }

    @Test
    fun `a derived command is not checked against the scope of the aggregate it changes`(): Unit = runTest {
        created()
        // Decision D199: a saga of bob's (a derived command, with a causation) acts on alice's cart.
        val root = Causation("bob-order", "example.order/tenant/o-1@1")
        suspend fun derived(body: Any, scope: Scope, requestId: String): CommandOutcome = kernel.execute(
            cartModel,
            Command("d-$requestId", requestId, ref, body, scope = scope, causation = root),
        )
        val added = derived(AddItem("apple", 1), Scope("bob", "space-b"), "derived-add") as CommandOutcome.Committed
        // The cart keeps its own scope: the derived command's is only a new aggregate's ownership and the audit.
        added.stream.scope.assert().isEqualTo(owned)
        // Handling bob's commit again is answered, though bob is outside the cart's scope.
        derived(AddItem("apple", 1), Scope("bob", "space-b"), "derived-add").assert()
            .isEqualTo(CommandOutcome.AlreadyCommitted(added.stream))
        // The same command from a caller (no causation) is refused, its retry too.
        send(
            AddItem("apple", 1),
            Scope("bob", "space-b")
        ).rejection().assert().isEqualTo(FrameworkCodes.AGGREGATE_NOT_FOUND)
        send(AddItem("apple", 1), Scope("bob", "space-b"), requestId = "derived-add")
            .rejection().assert().isEqualTo(FrameworkCodes.AGGREGATE_NOT_FOUND)
        versions().assert().containsExactly(1, 2)
    }

    @Test
    fun `a command whose aggregate has no id yet never reaches the kernel's decision`(): Unit = runTest {
        val unassigned = Command("c-x", "r-x", cartModel.type.unassigned("tenant"), CreateCart("ahoo"))
        runCatching { kernel.execute(cartModel, unassigned) }.exceptionOrNull()
            .assert().isInstanceOf(IllegalArgumentException::class.java)
        versions().assert().isEmpty()
    }

    @Test
    fun `an aggregate of its tenant decides no transfer of its owner`() {
        assertThrows<IllegalArgumentException> {
            aggregate<CartState>("example", "shelf") {
                ownership(Ownership.TENANT)
                initial { CartState(it.id) }
                decide<TransferOwner> { _, _ -> Decision.NoOp }
            }
        }.message.assert().contains("Ownership.TENANT")
    }
}
