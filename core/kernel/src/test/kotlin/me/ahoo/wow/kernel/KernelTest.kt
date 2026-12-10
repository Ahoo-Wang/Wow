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
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.test.runTest
import me.ahoo.test.asserts.assert
import me.ahoo.test.asserts.assertThrownBy
import me.ahoo.wow.api.aggregate.AggregateRef
import me.ahoo.wow.api.aggregate.Creation
import me.ahoo.wow.api.caller.Operator
import me.ahoo.wow.api.decide.Causation
import me.ahoo.wow.api.decide.Command
import me.ahoo.wow.api.decide.Decision
import me.ahoo.wow.api.lifecycle.Lifecycle
import me.ahoo.wow.api.result.FrameworkCodes
import me.ahoo.wow.kernel.memory.InMemoryEventLog
import me.ahoo.wow.spi.log.AppendOutcome
import me.ahoo.wow.spi.log.EventLog
import me.ahoo.wow.spi.log.EventStreamRecord
import me.ahoo.wow.spi.log.LogEntry
import me.ahoo.wow.spi.log.LogPosition
import me.ahoo.wow.spi.log.RequestLookup
import org.junit.jupiter.api.Test

class KernelTest {
    private val ref = cartModel.type.ref("tenant", "cart-1")
    private var sequence = 0

    private fun command(body: Any, requestId: String = "request-${++sequence}", expectedVersion: Int? = null) =
        Command(
            id = "command-${++sequence}",
            requestId = requestId,
            ref = ref,
            body = body,
            expectedVersion = expectedVersion
        )

    @Test
    fun `create then add commits one stream per command and evolves the state`() = runTest {
        val log = InMemoryEventLog()
        val kernel = Kernel(log)
        kernel.execute(
            cartModel,
            command(CreateCart("ahoo"))
        ).assert().isInstanceOf(CommandOutcome.Committed::class.java)
        val added = kernel.execute(cartModel, command(AddItem("apple", 2))) as CommandOutcome.Committed
        added.stream.version.assert().isEqualTo(2)
        (added.state as CartState).items.assert().containsEntry("apple", 2)
        log.read(ref).toList().map { it.events.single().name }
            .assert().containsExactly("example.cart.CartCreated", "example.cart.ItemAdded")
    }

    @Test
    fun `a command that does not create is rejected when the aggregate does not exist`() = runTest {
        val outcome = Kernel(InMemoryEventLog()).execute(cartModel, command(AddItem("apple", 1)))
        (outcome as CommandOutcome.Rejected).rejection.code.assert().isEqualTo(FrameworkCodes.AGGREGATE_NOT_FOUND)
    }

    @Test
    fun `a creating command is rejected when the aggregate exists`() = runTest {
        val kernel = Kernel(InMemoryEventLog())
        kernel.execute(cartModel, command(CreateCart("ahoo")))
        val outcome = kernel.execute(cartModel, command(CreateCart("other")))
        (outcome as CommandOutcome.Rejected).rejection.code.assert().isEqualTo(FrameworkCodes.AGGREGATE_EXISTS)
    }

    @Test
    fun `a command allowed to create acts on a missing and on an existing aggregate`() = runTest {
        val upsert = aggregate<CartState>("example", "cart") {
            initial { CartState(it.id) }
            decide<AddItem>(Creation.ALLOWED) { _, command -> Decision.events(ItemAdded(command.productId, 1)) }
            evolve<ItemAdded> { items[it.productId] = (items[it.productId] ?: 0) + it.quantity }
        }
        val kernel = Kernel(InMemoryEventLog())
        (
            kernel.execute(
                upsert,
                command(AddItem("apple", 1))
            ) as CommandOutcome.Committed
            ).stream.version.assert().isEqualTo(1)
        (
            kernel.execute(
                upsert,
                command(AddItem("apple", 1))
            ) as CommandOutcome.Committed
            ).stream.version.assert().isEqualTo(2)
    }

    @Test
    fun `an unhandled command type is rejected`() = runTest {
        val outcome = Kernel(InMemoryEventLog()).execute(cartModel, command("not a command"))
        (outcome as CommandOutcome.Rejected).rejection.code.assert().isEqualTo(FrameworkCodes.COMMAND_UNHANDLED)
    }

    @Test
    fun `a rejection writes nothing`() = runTest {
        val log = InMemoryEventLog()
        val kernel = Kernel(log)
        kernel.execute(cartModel, command(CreateCart("ahoo")))
        kernel.execute(cartModel, command(AddItem("a", 1)))
        kernel.execute(cartModel, command(AddItem("b", 1)))
        val outcome = kernel.execute(cartModel, command(AddItem("c", 1)))
        (outcome as CommandOutcome.Rejected).rejection.code.assert().isEqualTo("cart.full")
        log.read(ref).toList().size.assert().isEqualTo(3)
    }

    @Test
    fun `no events leave the aggregate unchanged`() = runTest {
        val kernel = Kernel(InMemoryEventLog())
        kernel.execute(cartModel, command(CreateCart("ahoo")))
        kernel.execute(cartModel, command(ClearCart("empty"))).assert().isEqualTo(CommandOutcome.Unchanged(1))
    }

    @Test
    fun `a suspending decide function runs like a plain one`() = runTest {
        val kernel = Kernel(InMemoryEventLog())
        kernel.execute(cartModel, command(CreateCart("ahoo")))
        kernel.execute(
            cartModel,
            command(CheckStock("apple"))
        ).assert().isInstanceOf(CommandOutcome.Committed::class.java)
    }

    @Test
    fun `an expected version that is not the current one is rejected`() = runTest {
        val kernel = Kernel(InMemoryEventLog())
        kernel.execute(cartModel, command(CreateCart("ahoo")))
        val outcome = kernel.execute(cartModel, command(AddItem("apple", 1), expectedVersion = 0))
        (outcome as CommandOutcome.Rejected).rejection.code.assert().isEqualTo(
            FrameworkCodes.AGGREGATE_VERSION_MISMATCH
        )
    }

    @Test
    fun `a retried command is not decided again`() = runTest {
        val log = InMemoryEventLog()
        val kernel = Kernel(log)
        kernel.execute(cartModel, command(CreateCart("ahoo")))
        val first = kernel.execute(
            cartModel,
            command(AddItem("apple", 1), requestId = "same")
        ) as CommandOutcome.Committed
        val retry = kernel.execute(cartModel, command(AddItem("apple", 1), requestId = "same"))
        retry.assert().isEqualTo(CommandOutcome.AlreadyCommitted(first.stream))
        log.read(ref).toList().size.assert().isEqualTo(2)
    }

    @Test
    fun `a request id reused by a command of another type is rejected`(): Unit = runTest {
        val kernel = Kernel(InMemoryEventLog())
        kernel.execute(cartModel, command(CreateCart("ahoo")))
        kernel.execute(cartModel, command(AddItem("apple", 1), requestId = "same"))
        val outcome = kernel.execute(cartModel, command(ClearCart("reused"), requestId = "same"))
        (outcome as CommandOutcome.Rejected).rejection.code.assert().isEqualTo(FrameworkCodes.COMMAND_REQUEST_ID_REUSED)
    }

    @Test
    fun `a request id reused by a command of the same type is taken for a retry`(): Unit = runTest {
        // Only the type name is compared (D46, D55): the body is not compared, and a changed command needs a new id.
        var decisions = 0
        val counting = aggregate<CartState>("example", "cart") {
            initial { CartState(it.id) }
            decide<CreateCart>(Creation.REQUIRED) { _, command -> Decision.events(CartCreated(command.owner)) }
            decide<AddItem> { _, command ->
                decisions++
                Decision.events(ItemAdded(command.productId, command.quantity))
            }
            decide<ClearCart> { _, _ -> Decision.NoOp }
            evolve<CartCreated> { owner = it.owner }
            evolve<ItemAdded> { items[it.productId] = (items[it.productId] ?: 0) + it.quantity }
        }
        val log = InMemoryEventLog()
        val cachedStates = HashMap<AggregateRef, CachedState>()
        val cache = object : StateCache {
            override fun take(ref: AggregateRef): CachedState? = cachedStates.remove(ref)
            override fun put(ref: AggregateRef, state: CachedState) {
                cachedStates[ref] = state
            }
        }
        val cachedKernel = Kernel(log, states = cache)
        cachedKernel.execute(counting, command(CreateCart("ahoo")))
        val first = cachedKernel.execute(
            counting,
            command(AddItem("apple", 1), requestId = "same")
        ) as CommandOutcome.Committed

        // Cached recent-requests path: same type + same request id + different body answers as the first's duplicate.
        cachedKernel.execute(counting, command(AddItem("pear", 5), requestId = "same"))
            .assert().isEqualTo(CommandOutcome.AlreadyCommitted(first.stream))
        decisions.assert().isEqualTo(1)

        // Fresh uncached kernel (log lookup path): same type + same request id + another body answers the same duplicate.
        val freshKernel = Kernel(log)
        freshKernel.execute(counting, command(AddItem("banana", 9), requestId = "same"))
            .assert().isEqualTo(CommandOutcome.AlreadyCommitted(first.stream))
        log.read(ref).toList().size.assert().isEqualTo(2)
        (freshKernel.stateAt(counting, ref, first.stream.version)?.state as CartState).items
            .assert().isEqualTo(mapOf("apple" to 1))
    }

    @Test
    fun `the stream records the command's model name, causation, headers and operator`(): Unit = runTest {
        val kernel = Kernel(InMemoryEventLog())
        val causation = Causation("root-command", "example.cart/tenant/other@2")
        val created = kernel.execute(
            cartModel,
            Command(
                "c-1",
                "r-1",
                ref,
                CreateCart("ahoo"),
                headers = mapOf("app" to "console"),
                causation = causation,
                operator = Operator("ahoo", "tenant"),
            ),
        ) as CommandOutcome.Committed
        created.stream.commandType.assert().isEqualTo("example.cart.CreateCart")
        created.stream.causation.assert().isEqualTo(causation)
        created.stream.headers.assert().isEqualTo(mapOf("app" to "console"))
        created.stream.operator.assert().isEqualTo(Operator("ahoo", "tenant"))
        val added = kernel.execute(cartModel, command(AddItem("apple", 1))) as CommandOutcome.Committed
        added.stream.causation.assert().isNull()
        added.stream.headers.assert().isEmpty()
        added.stream.operator.assert().isNull()
    }

    @Test
    fun `a command named by the model keeps its name when its class is renamed`(): Unit = runTest {
        val named = aggregate<CartState>("example", "cart") {
            initial { CartState(it.id) }
            decide<AddItem>(Creation.ALLOWED, name = "example.cart.PutItem") { _, command ->
                Decision.events(ItemAdded(command.productId, 1))
            }
            evolve<ItemAdded> { items[it.productId] = (items[it.productId] ?: 0) + it.quantity }
        }
        named.commandType(AddItem::class.java).name.assert().isEqualTo("example.cart.PutItem")
        named.findCommandType("example.cart.PutItem")?.type.assert().isEqualTo(AddItem::class.java)
        named.findCommandType("example.cart.AddItem").assert().isNull()
        val outcome = Kernel(
            InMemoryEventLog()
        ).execute(named, command(AddItem("apple", 1))) as CommandOutcome.Committed
        outcome.stream.commandType.assert().isEqualTo("example.cart.PutItem")
    }

    /** The cart after `AddItem` was renamed `PutItem`, keeping its former name as an alias (`@Alias`, D55). */
    private val renamed = aggregate<CartState>("example", "cart") {
        initial { CartState(it.id) }
        decide<CreateCart>(Creation.REQUIRED) { _, command -> Decision.events(CartCreated(command.owner)) }
        decide<AddItem>(name = "example.cart.PutItem") { _, command ->
            Decision.events(ItemAdded(command.productId, command.quantity))
        }
        decide<ClearCart> { _, _ -> Decision.NoOp }
        alias<AddItem>("example.cart.AddItem")
        evolve<CartCreated> { owner = it.owner }
        evolve<ItemAdded> { items[it.productId] = (items[it.productId] ?: 0) + it.quantity }
    }

    @Test
    fun `a request retried after its command was renamed is a duplicate, not a new command`(): Unit = runTest {
        val log = InMemoryEventLog()
        Kernel(log).execute(cartModel, command(CreateCart("ahoo")))
        val first = Kernel(log).execute(
            cartModel,
            command(AddItem("apple", 1), requestId = "same")
        ) as CommandOutcome.Committed
        first.stream.commandType.assert().isEqualTo("example.cart.AddItem")
        // A fresh kernel finds the stream by its request id, recorded under the former name.
        Kernel(log).execute(renamed, command(AddItem("apple", 1), requestId = "same"))
            .assert().isEqualTo(CommandOutcome.AlreadyCommitted(first.stream))
        log.read(ref).toList().size.assert().isEqualTo(2)
        // Another command reusing the request id is still rejected.
        val reused = Kernel(log).execute(renamed, command(ClearCart("reused"), requestId = "same"))
        (reused as CommandOutcome.Rejected).rejection.code.assert().isEqualTo(FrameworkCodes.COMMAND_REQUEST_ID_REUSED)
    }

    @Test
    fun `a command is found under its former name`() {
        renamed.commandType(AddItem::class.java).let {
            it.name.assert().isEqualTo("example.cart.PutItem")
            it.aliases.assert().containsExactly("example.cart.AddItem")
            it.isNamed("example.cart.AddItem").assert().isTrue()
            it.isNamed("example.cart.ClearCart").assert().isFalse()
        }
        renamed.findCommandType("example.cart.AddItem")?.type.assert().isEqualTo(AddItem::class.java)
        renamed.findCommandType("example.cart.PutItem")?.type.assert().isEqualTo(AddItem::class.java)
    }

    @Test
    fun `a command's former name cannot be another command's name`() {
        assertThrownBy<IllegalArgumentException> {
            aggregate<CartState>("example", "cart") {
                initial { CartState(it.id) }
                decide<AddItem>(name = "example.cart.PutItem") { _, _ -> Decision.NoOp }
                decide<ClearCart> { _, _ -> Decision.NoOp }
                alias<AddItem>("example.cart.ClearCart")
            }
        }
    }

    @Test
    fun `a command's former name is not its name, not blank, and not in the system namespace`() {
        assertThrownBy<IllegalArgumentException> {
            CommandType("example.cart.Put", AddItem::class.java, setOf("example.cart.Put"))
        }
        assertThrownBy<IllegalArgumentException> {
            aggregate<CartState>("example", "cart") {
                initial { CartState(it.id) }
                decide<AddItem> { _, _ -> Decision.NoOp }
                alias<AddItem>(" ")
            }
        }
        assertThrownBy<IllegalArgumentException> {
            aggregate<CartState>("example", "cart") {
                initial { CartState(it.id) }
                decide<AddItem> { _, _ -> Decision.NoOp }
                alias<AddItem>("${Lifecycle.NAMESPACE}.AddItem")
            }
        }
    }

    @Test
    fun `an alias of a type that is neither a command nor an event does not build`() {
        assertThrownBy<IllegalArgumentException> {
            aggregate<CartState>("example", "cart") {
                initial { CartState(it.id) }
                decide<AddItem> { _, _ -> Decision.NoOp }
                alias<CheckStock>("example.cart.Stock")
            }
        }
    }

    @Test
    fun `two command types of one aggregate cannot share a name`() {
        assertThrownBy<IllegalArgumentException> {
            aggregate<CartState>("example", "cart") {
                initial { CartState(it.id) }
                decide<AddItem>(name = "example.cart.Put") { _, _ -> Decision.NoOp }
                decide<ClearCart>(name = "example.cart.Put") { _, _ -> Decision.NoOp }
            }
        }
        assertThrownBy<IllegalArgumentException> { cartModel.commandType(String::class.java) }
    }

    @Test
    fun `a version conflict decides again on the newer state`() = runTest {
        val log = InMemoryEventLog()
        val kernel = Kernel(log)
        kernel.execute(cartModel, command(CreateCart("ahoo")))
        // Another writer commits between this command's load and its append.
        val racing = RacingLog(log) { Kernel(log).execute(cartModel, command(AddItem("pear", 1))) }
        val outcome = Kernel(racing).execute(cartModel, command(AddItem("apple", 1))) as CommandOutcome.Committed
        outcome.stream.version.assert().isEqualTo(3)
        (outcome.state as CartState).items.keys.assert().containsExactlyInAnyOrder("pear", "apple")
    }

    @Test
    fun `losing every attempt reports contention`() = runTest {
        val log = InMemoryEventLog()
        Kernel(log).execute(cartModel, command(CreateCart("ahoo")))
        val alwaysRacing = RacingLog(log, every = true) { Kernel(log).execute(cartModel, command(AddItem("pear", 1))) }
        Kernel(alwaysRacing, options = KernelOptions(maxAttempts = 2)).execute(cartModel, command(AddItem("apple", 1)))
            .assert().isEqualTo(CommandOutcome.Contended(2))
    }

    @Test
    fun `an unknown append that did commit is settled by the version slot`() = runTest {
        val log = InMemoryEventLog()
        Kernel(log).execute(cartModel, command(CreateCart("ahoo")))
        val outcome = Kernel(UnknownLog(log, commit = true)).execute(cartModel, command(AddItem("apple", 1)))
        // The slot holds this very append: a commit, not a duplicate (finding A1-1).
        val committed = outcome as CommandOutcome.Committed
        committed.stream.version.assert().isEqualTo(2)
        committed.position.assert().isEqualTo(log.positionOf(ref, 2))
        (committed.state as CartState).items.assert().containsEntry("apple", 1)
    }

    @Test
    fun `an unknown append whose slot holds another command of the request is a duplicate`() = runTest {
        val log = InMemoryEventLog()
        Kernel(log).execute(cartModel, command(CreateCart("ahoo")))
        // Another command carrying the same request id commits the slot first, say the caller's retry elsewhere.
        val racing = object : EventLog by log {
            override suspend fun append(stream: EventStreamRecord, transport: ByteArray?): AppendOutcome {
                log.append(stream.copyWith(commandId = "elsewhere"), transport)
                return AppendOutcome.Unknown(IllegalStateException("timeout"))
            }
        }
        val outcome = Kernel(racing).execute(cartModel, command(AddItem("apple", 1))) as CommandOutcome.AlreadyCommitted
        outcome.stream.commandId.assert().isEqualTo("elsewhere")
    }

    @Test
    fun `a duplicate the backend reports of this very append is its commit`() = runTest {
        val log = InMemoryEventLog()
        Kernel(log).execute(cartModel, command(CreateCart("ahoo")))
        // The backend retried the append internally: its second try met the stream its first one committed.
        val retrying = object : EventLog by log {
            override suspend fun append(stream: EventStreamRecord, transport: ByteArray?): AppendOutcome {
                log.append(stream, transport)
                return log.append(stream, transport)
            }
        }
        val committed = Kernel(retrying).execute(cartModel, command(AddItem("apple", 1))) as CommandOutcome.Committed
        committed.position.assert().isEqualTo(log.positionOf(ref, 2))
    }

    @Test
    fun `a duplicate the backend reports of another append of the request stays a duplicate`() = runTest {
        val log = InMemoryEventLog()
        Kernel(log).execute(cartModel, command(CreateCart("ahoo")))
        // The request's earlier append committed the slot at another time: this attempt is its duplicate.
        val earlier = object : EventLog by log {
            override suspend fun append(stream: EventStreamRecord, transport: ByteArray?): AppendOutcome {
                val committed = stream.copyWith(commitTime = stream.commitTime - 1)
                log.append(committed, transport)
                return AppendOutcome.AlreadyCommitted(committed)
            }
        }
        Kernel(earlier).execute(cartModel, command(AddItem("apple", 1)))
            .assert().isInstanceOf(CommandOutcome.AlreadyCommitted::class.java)
    }

    @Test
    fun `a conflict whose request is committed is a duplicate, not decided again`() = runTest {
        val log = InMemoryEventLog()
        Kernel(log).execute(cartModel, command(CreateCart("ahoo")))
        var appends = 0
        // Another attempt of the request committed the same version first; the backend compared the version first.
        val racing = object : EventLog by log {
            override suspend fun append(stream: EventStreamRecord, transport: ByteArray?): AppendOutcome {
                appends++
                log.append(stream.copyWith(commandId = "elsewhere"), transport)
                return AppendOutcome.Conflict(stream.version)
            }
        }
        val outcome = Kernel(racing).execute(cartModel, command(AddItem("apple", 1))) as CommandOutcome.AlreadyCommitted
        outcome.stream.commandId.assert().isEqualTo("elsewhere")
        appends.assert().isEqualTo(1)
    }

    @Test
    fun `a conflict whose request is this very append is its commit`() = runTest {
        val log = InMemoryEventLog()
        Kernel(log).execute(cartModel, command(CreateCart("ahoo")))
        val retrying = object : EventLog by log {
            override suspend fun append(stream: EventStreamRecord, transport: ByteArray?): AppendOutcome {
                log.append(stream, transport)
                return AppendOutcome.Conflict(stream.version)
            }
        }
        val committed = Kernel(retrying).execute(cartModel, command(AddItem("apple", 1))) as CommandOutcome.Committed
        committed.position.assert().isEqualTo(log.positionOf(ref, 2))
    }

    @Test
    fun `a conflict whose request cannot be looked up again is decided again`() = runTest {
        val log = InMemoryEventLog()
        Kernel(log).execute(cartModel, command(CreateCart("ahoo")))
        var raced = false
        val racing = object : EventLog by log {
            override suspend fun append(stream: EventStreamRecord, transport: ByteArray?): AppendOutcome {
                if (raced) {
                    return log.append(stream, transport)
                }
                raced = true
                Kernel(log).execute(cartModel, command(AddItem("pear", 1)))
                return log.append(stream, transport)
            }

            override suspend fun findByRequestId(ref: AggregateRef, requestId: String): EventStreamRecord? =
                if (raced) throw IllegalStateException("down") else null
        }
        val outcome = Kernel(racing).execute(cartModel, command(AddItem("apple", 1))) as CommandOutcome.Committed
        outcome.stream.version.assert().isEqualTo(3)
    }

    @Test
    fun `a stream the backend refuses fails the command, nothing appended`() = runTest {
        val log = InMemoryEventLog()
        Kernel(log).execute(cartModel, command(CreateCart("ahoo")))
        val refusing = object : EventLog by log {
            override suspend fun append(stream: EventStreamRecord, transport: ByteArray?): AppendOutcome =
                AppendOutcome.Rejected(IllegalArgumentException("unsupported Unicode escape sequence"))
        }
        runCatching { Kernel(refusing).execute(cartModel, command(AddItem("apple", 1))) }.exceptionOrNull()
            .assert().isInstanceOf(IllegalArgumentException::class.java)
        log.read(ref).toList().size.assert().isEqualTo(1)
    }

    @Test
    fun `a duplicate of this very append whose position cannot be read is unknown`() = runTest {
        val log = InMemoryEventLog()
        Kernel(log).execute(cartModel, command(CreateCart("ahoo")))
        var failing = true
        val retrying = object : EventLog by log {
            override suspend fun append(stream: EventStreamRecord, transport: ByteArray?): AppendOutcome {
                log.append(stream, transport)
                return log.append(stream, transport)
            }

            override suspend fun positionOf(ref: AggregateRef, version: Int): LogPosition? =
                if (failing) throw IllegalStateException("down") else null
        }
        val failed = Kernel(retrying).execute(cartModel, command(AddItem("apple", 1))) as CommandOutcome.Unknown
        failed.cause.message.assert().isEqualTo("down")
        failing = false
        val missing = Kernel(retrying).execute(cartModel, command(AddItem("pear", 1))) as CommandOutcome.Unknown
        missing.cause.message.assert().contains("without a position")
    }

    @Test
    fun `an unknown append whose slot cannot be read stays unknown`() = runTest {
        val log = InMemoryEventLog()
        Kernel(log).execute(cartModel, command(CreateCart("ahoo")))
        val unreadable = object : EventLog by log {
            override suspend fun append(stream: EventStreamRecord, transport: ByteArray?): AppendOutcome =
                AppendOutcome.Unknown(IllegalStateException("timeout"))

            override fun readEntries(ref: AggregateRef, fromVersion: Int, toVersion: Int): Flow<LogEntry> =
                throw IllegalStateException("down")
        }
        val unknown = Kernel(unreadable).execute(cartModel, command(AddItem("apple", 1))) as CommandOutcome.Unknown
        unknown.cause.suppressed.single().message.assert().isEqualTo("down")
    }

    @Test
    fun `an unknown append with an empty slot voids its request, which never commits, its retries answered voided`() =
        runTest {
            // #8523: the empty slot says only that nothing landed yet; the void makes sure nothing ever does.
            val log = InMemoryEventLog()
            Kernel(log).execute(cartModel, command(CreateCart("ahoo")))
            val add = command(AddItem("apple", 1))
            (Kernel(UnknownLog(log, commit = false)).execute(cartModel, add) as CommandOutcome.Rejected)
                .rejection.code.assert().isEqualTo(FrameworkCodes.COMMAND_REQUEST_VOIDED)
            (Kernel(log).execute(cartModel, add) as CommandOutcome.Rejected)
                .rejection.code.assert().isEqualTo(FrameworkCodes.COMMAND_REQUEST_VOIDED)
            log.read(ref).toList().map { it.version }.assert().containsExactly(1)
        }

    @Test
    fun `an unknown append whose slot reads empty, its stream found by the void, is committed`() = runTest {
        // The stream landed after the slot's read: the void meets its request key and answers it.
        val log = InMemoryEventLog()
        Kernel(log).execute(cartModel, command(CreateCart("ahoo")))
        Kernel(UnknownLog(log, commit = true, slotRead = false)).execute(cartModel, command(AddItem("apple", 1)))
            .assert().isInstanceOf(CommandOutcome.Committed::class.java)
    }

    @Test
    fun `an unknown append whose void fails stays unknown`() = runTest {
        // Never voided, the append may still commit: nothing is given up, nothing is answered for sure.
        val log = InMemoryEventLog()
        Kernel(log).execute(cartModel, command(CreateCart("ahoo")))
        Kernel(UnknownLog(log, commit = false, voids = false)).execute(cartModel, command(AddItem("apple", 1)))
            .assert().isInstanceOf(CommandOutcome.Unknown::class.java)
    }

    /** Runs [race] right before the first (or [every]) append. */
    private class RacingLog(
        private val log: EventLog,
        private val every: Boolean = false,
        private val race: suspend () -> Unit,
    ) : EventLog by log {
        private var raced = false

        override suspend fun append(stream: EventStreamRecord, transport: ByteArray?): AppendOutcome {
            if (every || !raced) {
                raced = true
                race()
            }
            return log.append(stream, transport)
        }
    }

    /** Reports every append as unknown, after committing it when [commit]. */
    /**
     * Answers every append unknown, having written it when [commit]; its slot read empty unless [slotRead], and its
     * void failing unless [voids].
     */
    private class UnknownLog(
        private val log: EventLog,
        private val commit: Boolean,
        private val slotRead: Boolean = true,
        private val voids: Boolean = true,
    ) : EventLog by log {
        override suspend fun append(stream: EventStreamRecord, transport: ByteArray?): AppendOutcome {
            if (commit) log.append(stream, transport)
            return AppendOutcome.Unknown(IllegalStateException("timeout"))
        }

        override suspend fun voidRequest(ref: AggregateRef, requestId: String): RequestLookup =
            if (voids) log.voidRequest(ref, requestId) else throw IllegalStateException("the store is unreachable")

        override fun read(ref: AggregateRef, fromVersion: Int, toVersion: Int): Flow<EventStreamRecord> =
            log.read(ref, fromVersion, toVersion)

        override fun readEntries(ref: AggregateRef, fromVersion: Int, toVersion: Int): Flow<LogEntry> =
            if (slotRead) log.readEntries(ref, fromVersion, toVersion) else emptyFlow()
    }
}
