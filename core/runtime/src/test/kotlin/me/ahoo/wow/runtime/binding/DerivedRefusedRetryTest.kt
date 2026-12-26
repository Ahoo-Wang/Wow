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

package me.ahoo.wow.runtime.binding

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateIdSource
import me.ahoo.wow.api.aggregate.AggregateRef
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.aggregate.Creation
import me.ahoo.wow.api.aggregate.Scope
import me.ahoo.wow.api.caller.Caller
import me.ahoo.wow.api.client.CommandRequest
import me.ahoo.wow.api.decide.Causation
import me.ahoo.wow.api.decide.Command
import me.ahoo.wow.api.decide.Decision
import me.ahoo.wow.api.problem.WowProblemException
import me.ahoo.wow.api.result.CommandResult
import me.ahoo.wow.api.result.FrameworkCodes
import me.ahoo.wow.api.result.Hop
import me.ahoo.wow.api.result.WaitPlan
import me.ahoo.wow.api.subscribe.CommandReceipt
import me.ahoo.wow.kernel.HandlerRetry
import me.ahoo.wow.kernel.Kernel
import me.ahoo.wow.kernel.ProcessorBinding
import me.ahoo.wow.kernel.RejectionBinding
import me.ahoo.wow.kernel.aggregate
import me.ahoo.wow.kernel.memory.InMemoryEventLog
import me.ahoo.wow.runtime.Executor
import me.ahoo.wow.runtime.admission.AdmissionReads
import me.ahoo.wow.runtime.admission.CommandBody
import me.ahoo.wow.runtime.admission.CommandValidator
import me.ahoo.wow.runtime.admission.CommittedRequests
import me.ahoo.wow.runtime.admission.CreationIds
import me.ahoo.wow.runtime.admission.RefusingLater
import me.ahoo.wow.runtime.admission.ServerCommandRequest
import me.ahoo.wow.runtime.admission.UnprovenRefusalException
import me.ahoo.wow.runtime.admission.admissionOf
import me.ahoo.wow.runtime.cluster.LoopbackClusterChannel
import me.ahoo.wow.runtime.node.AdmissionPlugins
import me.ahoo.wow.runtime.node.CommandOutcomeStatus
import me.ahoo.wow.runtime.node.InMemoryBackends
import me.ahoo.wow.runtime.node.ServiceNode
import me.ahoo.wow.runtime.node.fastNodeOptions
import me.ahoo.wow.runtime.wait.LocalSignalSender
import me.ahoo.wow.runtime.wait.SubscriptionDirectory
import me.ahoo.wow.runtime.wait.WaitCoordinator
import me.ahoo.wow.runtime.wait.WaitOptions
import me.ahoo.wow.runtime.wait.WaitRegistry
import me.ahoo.wow.spi.StorageUnavailableException
import me.ahoo.wow.spi.id.IdGenerators
import me.ahoo.wow.spi.wait.Origin
import org.junit.jupiter.api.Test
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean

/**
 * #10852 for the commands a saga derives to its own context: its handling is run again (a command beside it failed, the
 * node restarted before its checkpoint), and by now the validators refuse a command that committed. It is committed
 * still, never rejected, so the saga's `@OnRejected` handler undoes nothing that stands; and while its request cannot
 * be looked up, the handling fails and is run again.
 */
class DerivedRefusedRetryTest {
    private val root = Causation("root", "shop.order/$TENANT/o-1@2")
    private val log = InMemoryEventLog()
    private val reads = AdmissionReads(log)
    private val added = CopyOnWriteArrayList<Command<*>>()
    private val registry = WaitRegistry()
    private val coordinator = WaitCoordinator(
        Executor(Kernel(reads)),
        registry,
        SubscriptionDirectory.NONE,
        LocalSignalSender("node-1", registry),
        Origin(SHOP_SERVICE, "node-1"),
        WaitOptions(),
    )

    private fun derived(vararg validators: CommandValidator) = DerivedCommands(
        listOf(cartModel(added = added)),
        coordinator,
        admission = admissionOf(CreationIds(IdGenerators.DEFAULT, CommittedRequests.of(reads)), validators.toList()),
    )

    private fun adding(id: String = "c-1", ref: AggregateRef = CART.ref(TENANT, "alice")): Command<*> =
        Command(id, id, ref, AddItems(listOf("apple")), causation = root)

    @Test
    fun `a derived command that committed and is refused by now is committed again, not rejected`(): Unit = runBlocking {
        val derived = derived(RefusingLater(AddItems::class.java))
        val commands = listOf(adding(), adding("c-new", CART.unassigned(TENANT)))
        val first = derived.execute(commands, TENANT, null)
        first.rejected.assert().isEmpty()

        val again = derived.execute(commands, TENANT, null)

        again.rejected.assert().isEmpty()
        again.committed.map { it.result.duplicate }.assert().containsExactly(true, true)
        again.committed.map { it.result.ref }.assert().isEqualTo(first.committed.map { it.result.ref })
        added.assert().hasSize(2)
        // An operator's trigger reports the same.
        derived.executeDetailed(commands, TENANT).commands.map { it.status }.assert()
            .containsExactly(CommandOutcomeStatus.DUPLICATE, CommandOutcomeStatus.DUPLICATE)
    }

    @Test
    fun `a refused derived command whose request cannot be looked up fails the handling, and rejects nothing`(): Unit =
        runBlocking {
            val derived = derived(RefusingLater(AddItems::class.java))
            derived.execute(listOf(adding()), TENANT, null)
            reads.unavailable = true

            val failure = runCatching { derived.execute(listOf(adding()), TENANT, null) }.exceptionOrNull()
            failure.assert().isInstanceOf(WowProblemException::class.java)
            (failure as WowProblemException).code.assert().isEqualTo(FrameworkCodes.STORAGE_UNAVAILABLE)
            failure.cause.assert().isInstanceOf(StorageUnavailableException::class.java)

            // An operator's trigger reports every command: this one failed, which says nothing of what it is.
            val reported = derived.executeDetailed(listOf(adding()), TENANT)
            reported.rejected.assert().isEmpty()
            reported.commands.single().let { command ->
                command.status.assert().isEqualTo(CommandOutcomeStatus.FAILED)
                command.error!!.code.assert().isEqualTo(FrameworkCodes.STORAGE_UNAVAILABLE)
            }
        }

    /** Its validator gives no answer, and nothing looked its request up: "failed" would say that nothing committed. */
    @Test
    fun `a derived command whose admission throws is reported as unknown, never as one that committed nothing`(): Unit =
        runBlocking {
            derived().execute(listOf(adding()), TENANT, null)

            val reported = derived(CommandValidator { error("secret") }).executeDetailed(listOf(adding()), TENANT)

            reported.rejected.assert().isEmpty()
            reported.commands.single().let { command ->
                command.status.assert().isEqualTo(CommandOutcomeStatus.FAILED)
                command.error!!.code.assert().isEqualTo(FrameworkCodes.COMMAND_UNKNOWN)
                command.error!!.message.assert().contains("IllegalStateException").doesNotContain("secret")
            }
        }

    @Test
    fun `an invalid unaddressed non-creation command fails the handling as unproven`(): Unit = runBlocking {
        val derived = derived(RefusingLater(RemoveItems::class.java, taken = 0))
        val unaddressed = Command(
            "c-rm",
            "c-rm",
            CART.unassigned(TENANT),
            RemoveItems(listOf("apple")),
            causation = root,
        )

        val failure = runCatching { derived.execute(listOf(unaddressed), TENANT, null) }.exceptionOrNull()
        failure.assert().isInstanceOf(UnprovenRefusalException::class.java)
        (failure as UnprovenRefusalException).code.assert().isEqualTo(FrameworkCodes.COMMAND_INVALID)
    }

    @Test
    fun `an unaddressed owner-id command that committed and is refused by now is answered as its duplicate`(): Unit =
        runBlocking {
            val ownedType = AggregateType(SHOP, "owned-cart")
            val ownedModel = aggregate<CartState>(SHOP, "owned-cart") {
                id(AggregateIdSource.OWNER)
                initial { CartState() }
                decide<AddItems>(Creation.ALLOWED) { _, body -> Decision.events(ItemsAdded(body.items)) }
                evolve<ItemsAdded> { items = items + it.items }
            }
            val derived = DerivedCommands(
                listOf(ownedModel),
                coordinator,
                admission = admissionOf(
                    CreationIds(IdGenerators.DEFAULT, CommittedRequests.of(reads)),
                    listOf(RefusingLater(AddItems::class.java)),
                ),
            )
            val owned = Command(
                "c-own",
                "c-own",
                ownedType.unassigned(TENANT),
                AddItems(listOf("apple")),
                scope = Scope(ownerId = "alice"),
                causation = root,
            )

            val first = derived.execute(listOf(owned), TENANT, null)
            first.committed.single().result.ref.assert().isEqualTo(ownedType.ref(TENANT, "alice"))

            val again = derived.execute(listOf(owned), TENANT, null)
            again.rejected.assert().isEmpty()
            again.committed.single().result.duplicate.assert().isTrue()
            again.committed.single().result.ref.assert().isEqualTo(ownedType.ref(TENANT, "alice"))
        }

    @Test
    fun `executeDetailed reports a validator's own cancellation as unknown instead of failing the batch`(): Unit =
        runBlocking {
            val reported = derived(CommandValidator { throw CancellationException("timed out") })
                .executeDetailed(listOf(adding()), TENANT)
            reported.rejected.assert().isEmpty()
            reported.commands.single().let { command ->
                command.status.assert().isEqualTo(CommandOutcomeStatus.FAILED)
                command.error!!.code.assert().isEqualTo(FrameworkCodes.COMMAND_UNKNOWN)
            }
        }

    @Test
    fun `a derived command refused the first time is rejected as invalid after one lookup, and appends nothing`(): Unit =
        runBlocking {
            val derived = derived(RefusingLater(AddItems::class.java, taken = 0))

            val rejected = derived.execute(listOf(adding()), TENANT, null).rejected.single()

            rejected.error.code.assert().isEqualTo(FrameworkCodes.COMMAND_INVALID)
            rejected.error.violations.assert().containsExactly(RefusingLater.VIOLATION)
            reads.lookups.assert().containsExactly("c-1")
            reads.claims.assert().isEmpty()
            log.read(CART.ref(TENANT, "alice")).toList().assert().isEmpty()
        }

    /** The saga's first handling fails after its first command committed: the second one's validator gives no answer. */
    @Test
    fun `a saga handled again whose committed command is refused by now runs no @OnRejected handler`(): Unit =
        runBlocking {
            val rejections = CopyOnWriteArrayList<CommandReceipt.Rejected<*>>()
            val saga = ProcessorBinding.saga(
                "CartSaga",
                "onOrderPlaced",
                OrderState::class.java,
                retry = HandlerRetry(maxAttempts = 3),
                rejections = listOf(
                    RejectionBinding.of("CartSaga", "onAddRejected", AddItems::class.java) { rejected, _ ->
                        emptyList<CommandRequest<*>>().also { rejections += rejected }
                    },
                ),
                derives = listOf(AddItems::class.java, RemoveItems::class.java),
            ) { event, _ ->
                val cart = CART.ref(event.ref.tenantId, checkNotNull(event.scope.ownerId))
                // To one cart, so in turn: the first has committed once the second is checked.
                event.events.filterIsInstance<Placed>().flatMap {
                    listOf(CommandRequest.to(cart, AddItems(it.items)), CommandRequest.to(cart, RemoveItems(it.items)))
                }
            }
            val failedOnce = AtomicBoolean()
            val failing = CommandValidator { command ->
                check(command.body !is RemoveItems || failedOnce.getAndSet(true)) { "No answer." }
                emptyList()
            }
            val backends = InMemoryBackends(partitions = 4)
            val node = ServiceNode(
                SHOP_SERVICE,
                "node-1",
                "node-1.internal:9090",
                listOf(orderModel(), cartModel(added = added)),
                shopManifest(),
                backends,
                LoopbackClusterChannel(),
                options = fastNodeOptions(),
                admission = AdmissionPlugins(validators = listOf(RefusingLater(AddItems::class.java), failing)),
                subscriptions = SubscriptionBindings(mapOf(SHOP to listOf(saga))),
            )
            try {
                node.start()
                val handled = node.gateway.send(
                    ServerCommandRequest(
                        context = SHOP,
                        aggregate = "order",
                        command = "Place",
                        body = CommandBody.of("""{"items":["apple"]}"""),
                        caller = Caller(TENANT, Scope(ownerId = "alice")),
                        aggregateId = "o-1",
                        wait = WaitPlan.of(Hop.committed(), Hop.handled(saga.name)),
                    ),
                ).toList().last()

                handled.status.assert().describedAs(handled.toString()).isEqualTo(CommandResult.Status.SUCCEEDED)
                failedOnce.get().assert().isTrue()
                rejections.assert().isEmpty()
                added.assert().hasSize(1)
                backends.opened.getValue(SHOP).log.read(CART.ref(TENANT, "alice")).toList().assert().hasSize(2)
            } finally {
                node.stop()
            }
        }
}
