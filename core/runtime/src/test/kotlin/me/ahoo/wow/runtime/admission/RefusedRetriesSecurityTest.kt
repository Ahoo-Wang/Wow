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

package me.ahoo.wow.runtime.admission

import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.access.accessPolicy
import me.ahoo.wow.api.aggregate.Scope
import me.ahoo.wow.api.caller.Caller
import me.ahoo.wow.api.caller.TargetScope
import me.ahoo.wow.api.decide.RejectedException
import me.ahoo.wow.api.decide.Rejection
import me.ahoo.wow.api.result.CommandResult
import me.ahoo.wow.api.result.FrameworkCodes
import me.ahoo.wow.api.result.WaitPlan
import me.ahoo.wow.api.schedule.EnableJob
import me.ahoo.wow.api.schedule.JobScope
import me.ahoo.wow.api.schedule.ScheduleJobs
import me.ahoo.wow.api.schedule.ScheduleRule
import me.ahoo.wow.kernel.Kernel
import me.ahoo.wow.kernel.WritePolicies
import me.ahoo.wow.kernel.schedule.ScheduleJob
import me.ahoo.wow.kernel.schedule.ScheduleJobModel
import me.ahoo.wow.runtime.Executor
import me.ahoo.wow.runtime.schedule.ShardedJobs
import me.ahoo.wow.spi.auth.Authorization
import org.junit.jupiter.api.Test

/**
 * What a refused retry must not tell (#10852): that a request id a caller names has committed, when the caller may not
 * hear it. Whom admission refuses before its transformers, its request is never looked up. Whom it authorized and the
 * kernel would not answer, by the aggregate's scope, its access policy, or because the request is another command's,
 * gets the validators' refusal, the one an unused request id gets. Each answer is compared whole, but for the ids and
 * the time of its own request. That the rightful sender is answered is [RefusedRetriesTest]'s.
 */
class RefusedRetriesSecurityTest : CommandGatewayFixtures() {
    private val reads = AdmissionReads(log)
    private val refusing = CommandValidator { listOf(RefusingLater.VIOLATION) }

    private fun refusing(
        authorizer: CommandAuthorizer = CommandAuthorizer.ALLOW_ALL,
        transformers: List<CommandTransformer> = emptyList(),
        validator: CommandValidator = refusing,
    ) = gateway(authorizer, transformers, listOf(validator), committed = CommittedRequests.of(reads))

    /** Commits an item of alice's under [used], to [cart] or, without one, to the cart its admission chose. */
    private suspend fun commit(cart: String? = "cart-1", used: String = USED) {
        val adding = request(aggregateId = cart, requestId = used, wait = WaitPlan.COMMITTED)
        gateway(committed = CommittedRequests.of(log)).execute(adding)
            .status.assert().isEqualTo(CommandResult.Status.SUCCEEDED)
    }

    /** What this result tells, whichever request it answers. */
    private fun CommandResult.told() = copyWith(commandId = "c", requestId = "r", correlationId = "c", signalTime = 0L)

    /** What [request] is answered under [used], a committed request id: word for word what it is under an unused one. */
    private suspend fun CommandGateway.toldNothing(
        used: String = USED,
        request: (String) -> ServerCommandRequest,
    ): String {
        val before = decided.size
        val unused = execute(request("r-unused"))
        execute(request(used)).told().assert().isEqualTo(unused.told())
        unused.status.assert().isEqualTo(CommandResult.Status.REJECTED)
        decided.assert().hasSize(before)
        return unused.error!!.code
    }

    private suspend fun appended(): Long = (0 until log.partitions).sumOf { log.head(it) ?: 0L }

    @Test
    fun `an authorizer's refusal tells nothing of a commit, and looks nothing up`(): Unit = runBlocking {
        listOf("cart-1", null).forEach { cart ->
            commit(cart, "r-$cart")
            // Alice may no longer reach the cart she added to.
            refusing(authorizer = { _, _ -> Authorization.Denied("Moved to another desk.") })
                .toldNothing("r-$cart") { request(aggregateId = cart, requestId = it) }
                .assert().isEqualTo(FrameworkCodes.AUTH_FORBIDDEN)
        }
        reads.lookups.assert().isEmpty()
    }

    /** Looked up all the same (#10876): the transformer may have sent an earlier attempt where its caller still may. */
    @Test
    fun `an authorizer's refusal of what a transformer made tells nothing of a commit`(): Unit =
        runBlocking {
            commit()
            val adding = object : CommandTransformer {
                override val input = model.commandType(Checkout::class.java)

                override suspend fun transform(input: CommandInput): CommandTarget =
                    CommandTarget(model.commandType(AddItem::class.java), AddItem("apple"), "cart-1")
            }
            val authorizer = CommandAuthorizer { _, action ->
                if (action.commandIs<AddItem>()) Authorization.Denied("Closed.") else Authorization.Allowed
            }
            refusing(authorizer, listOf(adding)).toldNothing { request("Checkout", "{}", requestId = it) }
                .assert().isEqualTo(FrameworkCodes.AUTH_FORBIDDEN)
            reads.lookups.assert().containsExactly("r-unused", USED)
        }

    @Test
    fun `a request for another tenant or target is refused telling nothing of a commit, and looks nothing up`(): Unit =
        runBlocking {
            commit()
            val gateway = refusing()
            gateway.toldNothing { request(requestId = it).copyWith(tenantId = "globex") }
                .assert().isEqualTo(FrameworkCodes.COMMAND_MALFORMED)
            gateway.toldNothing { request(requestId = it, target = TargetScope(scope = Scope("bob"))) }
                .assert().isEqualTo(FrameworkCodes.AUTH_FORBIDDEN)
            reads.lookups.assert().isEmpty()
        }

    @Test
    fun `a caller out of the aggregate's scope is told its command is invalid, and nothing of the commit`(): Unit =
        runBlocking {
            listOf("cart-1", null).forEach { cart ->
                commit(cart, "r-$cart")
                refusing().toldNothing("r-$cart") { request(caller = bob, aggregateId = cart, requestId = it) }
                    .assert().isEqualTo(FrameworkCodes.COMMAND_INVALID)
                // Its sender is told: the answer above is bob's, not the gateway's to everyone.
                refusing().execute(request(aggregateId = cart, requestId = "r-$cart", wait = WaitPlan.COMMITTED))
                    .duplicate.assert().isTrue()
            }
        }

    @Test
    fun `a caller the access policy keeps from the aggregate is told its command is invalid, and nothing of the commit`():
        Unit = runBlocking {
        val clerks = accessPolicy(Cart::class.java) {
            read { caller -> allowIf(caller.hasRole("clerk")) }
            write { allowAll() }
        }
        val policies = WritePolicies { clerks }
        val coordinator = coordinator(executor = Executor(Kernel(log, policies = policies)))
        val gateway = gateway(
            validators = listOf(RefusingLater(AddItem::class.java)),
            coordinator = coordinator,
            committed = CommittedRequests.of(reads),
            policies = policies,
        )
        val clerk = Caller.of(TENANT, Scope("alice", "home"), "clara", roles = listOf("clerk"))
        val adding = request(caller = clerk, requestId = USED, wait = WaitPlan.COMMITTED)
        gateway.execute(adding).status.assert().isEqualTo(CommandResult.Status.SUCCEEDED)

        // In the scope of the cart, and no clerk.
        gateway.toldNothing { request(requestId = it) }.assert().isEqualTo(FrameworkCodes.COMMAND_INVALID)
        gateway.execute(adding).duplicate.assert().isTrue()
    }

    @Test
    fun `a request id another command or another aggregate used is told as invalid, and nothing of the commit`(): Unit =
        runBlocking {
            commit()
            val gateway = refusing()
            gateway.toldNothing { request("OpenCart", "{}", requestId = it) }
                .assert().isEqualTo(FrameworkCodes.COMMAND_INVALID)
            gateway.toldNothing { request("OpenCart", "{}", aggregateId = null, requestId = it) }
                .assert().isEqualTo(FrameworkCodes.COMMAND_INVALID)
            gateway.toldNothing { request(aggregateId = "cart-2", requestId = it) }
                .assert().isEqualTo(FrameworkCodes.COMMAND_INVALID)
        }

    @Test
    fun `a command refused the first time is looked up once, or never without a request id, and appends nothing`(): Unit =
        runBlocking {
            val gateway = refusing()
            listOf("cart-1", null).forEach { cart ->
                val refused = gateway.execute(request(aggregateId = cart, requestId = "r-$cart"))
                refused.assertRefused(FrameworkCodes.COMMAND_INVALID)
                refused.error!!.violations.assert().containsExactly(RefusingLater.VIOLATION)
            }
            reads.lookups.assert().containsExactly("r-cart-1", "r-null")

            gateway.execute(request()).assertRefused(FrameworkCodes.COMMAND_INVALID)
            gateway.execute(request(aggregateId = null)).assertRefused(FrameworkCodes.COMMAND_INVALID)

            reads.lookups.assert().hasSize(2)
            reads.claims.assert().isEmpty()
            appended().assert().isZero()
            decided.assert().isEmpty()
        }

    @Test
    fun `what the validators do not refuse is looked up for no refusal`(): Unit = runBlocking {
        commit()
        val gateway = refusing()
        gateway.execute(request(body = "[]", requestId = USED)).assertRefused(FrameworkCodes.COMMAND_MALFORMED)
        gateway.execute(request(aggregateId = "c".repeat(257), requestId = USED))
            .assertRefused(FrameworkCodes.COMMAND_MALFORMED)
        gateway.execute(request("Checkout", "{}", aggregateId = null, requestId = USED))
            .assertRefused(FrameworkCodes.COMMAND_MALFORMED)
        // A validator that throws refuses nothing.
        val failing = refusing(validator = { error("No answer.") })
        runCatching { failing.execute(request(requestId = USED)) }.exceptionOrNull()
            .assert().isInstanceOf(IllegalStateException::class.java)
        reads.lookups.assert().isEmpty()
    }

    /** A rejection is looked up too (#10876, [TransformedRetries]), for a commit that was made of its input alone. */
    @Test
    fun `a transformer's rejection of a request that committed untransformed tells nothing of the commit`(): Unit =
        runBlocking {
            commit()
            val rejecting = object : CommandTransformer {
                override val input = model.commandType(AddItem::class.java)

                override suspend fun transform(input: CommandInput): CommandTarget =
                    throw RejectedException(Rejection("sold-out", "None is left."))
            }
            refusing(transformers = listOf(rejecting)).toldNothing { request(requestId = it) }
                .assert().isEqualTo("shop.cart.sold-out")
            reads.lookups.assert().containsExactly("r-unused", USED)
            // One without a request id is new.
            refusing(transformers = listOf(rejecting)).execute(request()).assertRefused("shop.cart.sold-out")
            reads.lookups.assert().hasSize(2)
        }

    /** Its request commits under each shard's own request id, never under the one it is sent with. */
    @Test
    fun `a sharded job's command the validators refuse is looked up under no request id`(): Unit = runBlocking {
        val sweep = ScheduleJob("sweep", ScheduleRule.Cron("0 0 5 * * *"), JobScope.SHARDED)
        val gateway = CommandGateway(
            ModelRegistry(listOf(ScheduleJobModel.model(CONTEXT, listOf(sweep)))),
            mapOf(CONTEXT to coordinator),
            validators = listOf(refusing),
            committed = CommittedRequests.of(reads),
            policies = WritePolicies.NONE,
            fanOut = ShardedJobs.of(mapOf(CONTEXT to listOf(sweep)), mapOf(CONTEXT to log.partitions)),
        )
        gateway.execute(
            ServerCommandRequest(
                context = CONTEXT,
                aggregate = ScheduleJobs.AGGREGATE,
                command = ScheduleJobs.ENABLE_JOB,
                body = CommandBody.Value(EnableJob(sweep.name)),
                caller = Caller.of(Caller.DEFAULT_TENANT, subject = "operator"),
                aggregateId = sweep.name,
                requestId = "r-enable",
            ),
        ).assertRefused(FrameworkCodes.COMMAND_INVALID)
        reads.lookups.assert().isEmpty()
    }

    /** A voided request holds no scope and says nothing committed, matching the kernel. */
    @Test
    fun `a stranger's refused command on a voided request id answers request-voided without leaking a commit`(): Unit =
        runBlocking {
            log.voidRequest(model.type.ref(TENANT, "cart-1"), "r-void-stranger", null)
            val gateway = refusing()

            gateway.execute(request(caller = bob, requestId = "r-void-stranger"))
                .assertRefused(FrameworkCodes.COMMAND_REQUEST_VOIDED)
        }

    private companion object {
        const val USED = "r-used"
    }
}
