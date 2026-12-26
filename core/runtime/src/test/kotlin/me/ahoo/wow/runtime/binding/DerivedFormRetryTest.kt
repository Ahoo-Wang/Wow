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

import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateIdSource
import me.ahoo.wow.api.aggregate.Creation
import me.ahoo.wow.api.aggregate.Scope
import me.ahoo.wow.api.caller.Caller
import me.ahoo.wow.api.decide.Causation
import me.ahoo.wow.api.decide.Command
import me.ahoo.wow.api.decide.Decision
import me.ahoo.wow.api.problem.WowProblemException
import me.ahoo.wow.api.result.FrameworkCodes
import me.ahoo.wow.kernel.AggregateModel
import me.ahoo.wow.kernel.Kernel
import me.ahoo.wow.kernel.aggregate
import me.ahoo.wow.kernel.memory.InMemoryEventLog
import me.ahoo.wow.runtime.Executor
import me.ahoo.wow.runtime.admission.AdmissionReads
import me.ahoo.wow.runtime.admission.CommittedRequests
import me.ahoo.wow.runtime.admission.CreationIds
import me.ahoo.wow.runtime.admission.UnprovenRefusalException
import me.ahoo.wow.runtime.admission.admissionOf
import me.ahoo.wow.runtime.wait.LocalSignalSender
import me.ahoo.wow.runtime.wait.SubscriptionDirectory
import me.ahoo.wow.runtime.wait.WaitCoordinator
import me.ahoo.wow.runtime.wait.WaitOptions
import me.ahoo.wow.runtime.wait.WaitRegistry
import me.ahoo.wow.spi.StorageUnavailableException
import me.ahoo.wow.spi.id.IdGenerators
import me.ahoo.wow.spi.tenant.TenantPolicy
import me.ahoo.wow.spi.wait.Origin
import org.junit.jupiter.api.Test
import java.util.concurrent.CopyOnWriteArrayList

/**
 * #11059 for the commands a saga derives to its own context: one refused for its form by now (its tenant, or that it
 * names no aggregate and creates none any more) whose request committed is committed still, never rejected.
 */
class DerivedFormRetryTest {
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

    private fun derived(
        model: AggregateModel<*> = cartModel(added = added),
        tenants: TenantPolicy = TenantPolicy.CALLERS,
    ) = DerivedCommands(
        listOf(model),
        coordinator,
        admission = admissionOf(CreationIds(IdGenerators.DEFAULT, CommittedRequests.of(reads)), tenants = tenants),
    )

    private fun adding(tenant: String = TENANT, id: String = "c-1", caller: Caller? = null) =
        Command(id, id, CART.ref(tenant, "alice"), AddItems(listOf("apple")), causation = root, caller = caller)

    @Test
    fun `a command to a tenant its type is fixed out of by now is committed still`(): Unit = runBlocking {
        derived().execute(listOf(adding("other")), TENANT, null).rejected.assert().isEmpty()
        val fixed = derived(tenants = fixedTo("one"))

        val again = fixed.execute(listOf(adding("other")), TENANT, null)

        again.rejected.assert().isEmpty()
        again.committed.single().result.duplicate.assert().isTrue()
        added.assert().hasSize(1)
        fixed.execute(listOf(adding("other", "c-2")), TENANT, null).rejected.single()
            .error.code.assert().isEqualTo(FrameworkCodes.COMMAND_MALFORMED)
        added.assert().hasSize(1)
        reads.unavailable = true
        val failure = runCatching { fixed.execute(listOf(adding("other")), TENANT, null) }.exceptionOrNull()
        failure.assert().isInstanceOf(WowProblemException::class.java)
        (failure as WowProblemException).code.assert().isEqualTo(FrameworkCodes.STORAGE_UNAVAILABLE)
        failure.cause.assert().isInstanceOf(StorageUnavailableException::class.java)
    }

    @Test
    fun `a creation that names no aggregate is committed still once its command creates none`(): Unit = runBlocking {
        val unaddressed =
            Command("c-1", "c-1", CART.unassigned(TENANT), AddItems(listOf("apple")), causation = root)
        val first = derived().execute(listOf(unaddressed), TENANT, null).committed.single().result
        val later = aggregate<CartState>(SHOP, "cart") {
            initial { CartState() }
            decide<AddItems> { _, body -> Decision.events(ItemsAdded(body.items)) }
            evolve<ItemsAdded> { items = items + it.items }
        }

        val again = derived(later).execute(listOf(unaddressed), TENANT, null)

        again.rejected.assert().isEmpty()
        again.committed.single().result.duplicate.assert().isTrue()
        again.committed.single().result.ref.assert().isEqualTo(first.ref)
        val unprovable = runCatching {
            derived(later).execute(listOf(unaddressed.copyWith(id = "c-2", requestId = "c-2")), TENANT, null)
        }.exceptionOrNull()
        unprovable.assert().isInstanceOf(UnprovenRefusalException::class.java)
        (unprovable as UnprovenRefusalException).code.assert().isEqualTo(FrameworkCodes.COMMAND_MALFORMED)
        reads.claims.assert().isEmpty()
    }

    @Test
    fun `an owner's id too long by now is looked up where it committed, and refused when it did not`(): Unit =
        runBlocking {
            val owned = aggregate<CartState>(SHOP, "cart") {
                id(AggregateIdSource.OWNER)
                initial { CartState() }
                decide<AddItems>(Creation.ALLOWED) { _, body -> Decision.events(ItemsAdded(body.items)) }
                evolve<ItemsAdded> { items = items + it.items }
            }
            val owner = "o".repeat(300)
            val command = Command(
                "c-1",
                "c-1",
                CART.unassigned(TENANT),
                AddItems(listOf("apple")),
                scope = Scope(owner),
                causation = root,
            )
            derived(owned).execute(listOf(command), TENANT, null).rejected.assert().hasSize(1)
            // As a release that took such an id committed it.
            Kernel(log).execute(owned, command.copyWith(ref = CART.ref(TENANT, owner)))

            derived(owned).execute(listOf(command), TENANT, null)
                .committed.single().result.duplicate.assert().isTrue()
        }

    @Test
    fun `a command that carries a caller or has no causation has nothing looked up`(): Unit = runBlocking {
        val alice = Caller.of("other", subject = "alice")
        derived().execute(listOf(adding("other")), TENANT, null)
        reads.inPartition.clear()
        reads.acrossType.clear()
        runCatching {
            derived(tenants = fixedTo("one")).execute(listOf(adding("other", caller = alice)), TENANT, null)
        }.exceptionOrNull().assert().isInstanceOf(UnprovenRefusalException::class.java)
        val nonDerived = Command("c-1", "c-1", CART.ref("other", "alice"), AddItems(listOf("apple")))
        runCatching {
            derived(tenants = fixedTo("one")).execute(listOf(nonDerived), TENANT, null)
        }.exceptionOrNull().assert().isInstanceOf(UnprovenRefusalException::class.java)
        reads.lookups.assert().isEmpty()
    }

    private fun fixedTo(tenant: String): TenantPolicy = TenantPolicy.fixed(mapOf(CART to tenant))
}
