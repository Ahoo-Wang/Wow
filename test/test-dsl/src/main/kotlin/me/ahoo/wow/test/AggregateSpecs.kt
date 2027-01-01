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

package me.ahoo.wow.test

import me.ahoo.wow.api.access.AccessPolicy
import me.ahoo.wow.api.caller.Caller
import me.ahoo.wow.kernel.AggregateIds
import me.ahoo.wow.kernel.AggregateModel
import me.ahoo.wow.kernel.CallerAdmission
import me.ahoo.wow.spi.tenant.TenantPolicy
import org.junit.jupiter.api.DynamicNode
import java.time.Instant
import java.util.stream.Stream

/**
 * Specifies an aggregate's behaviour as given events, a command and the expected outcome, against the real kernel
 * and an in-memory log:
 *
 * ```kotlin
 * aggregateSpec(cartModel) {
 *     given(CartCreated("ahoo"))
 *     whenCommand(AddItem("apple", 1)) {
 *         expectEvents(ItemAdded("apple", 1))
 *         expectState { items.assert().containsEntry("apple", 1) }
 *     }
 * }
 * ```
 *
 * The kernel checks that deciding never changes the state: a decide function or after hook that assigns state
 * fails the specification. Each committed state is also rebuilt from its events under alternate JVM default time zones
 * (`GMT+14:00`, `GMT-11:00`) and locales (`tr-TR`, `en-US`) and restored in `finally`; projects that enable parallel
 * JUnit execution (`junit.jupiter.execution.parallel.enabled=true`) should annotate spec classes (and any other
 * default-sensitive tests) with `@ResourceLock(Resources.TIME_ZONE)` and `@ResourceLock(Resources.LOCALE)`.
 *
 * Time stands still at [start] until [AggregateSpec.advanceTime] moves it: the time a decision reads
 * ([me.ahoo.wow.api.decide.DecideScope.now]), which its commit is recorded at, and the due times of
 * the commands the aggregate schedules, are read from it. Advancing the time sends the aggregate the
 * commands it scheduled for itself that are then due, as the runtime would, each with its slot
 * ([me.ahoo.wow.api.decide.Command.schedule]) and a request id that is derived, and is the same for every send of one
 * occurrence. A cron rule steps through its slots as the
 * runtime's firing loop does: advancing past several of them sends only the latest, the others counted as skipped,
 * unless the rule catches up ([me.ahoo.wow.api.schedule.Misfire.CATCH_UP]), which sends each in turn:
 *
 * ```kotlin
 * aggregateSpec(orderModel) {
 *     whenCommand(PlaceOrder(...)) {
 *         expectScheduled("pay-timeout", CancelOrder("unpaid"), ScheduleRule.after(30.minutes))
 *     }
 *     advanceTime(30.minutes) { expectEvents(OrderCancelled("unpaid")) }
 * }
 * ```
 *
 * The ids a decide function takes ([me.ahoo.wow.api.decide.DecideScope.ids]) are [SequentialIds]:
 * `id-1`, `id-2`… and `<aggregate>-1`… for aggregate ids, counted across the specification.
 *
 * Scenarios that share a prefix [AggregateSpec.fork] from it, at the current point, at one marked with
 * [AggregateSpec.ref], or after a command from inside its checks ([Expectations.fork]): each fork runs on its own
 * copy of the aggregate, its log, timers, reservations, ids and time, so its commands do not reach
 * the others, and nothing before the fork runs again: a domain service the decide functions call is not called
 * again for the prefix.
 *
 * The commands are sent by [caller], as the command gateway admits a caller's command: in its scope, by its
 * operator, with its application as the request fact `app_id` ([CallerAdmission]); none (an anonymous caller in no
 * scope) by default. The aggregate is in [tenantId], the caller's tenant by default. [fixedTenant] is the type's
 * fixed tenant, as the host fixes it (`wow.aggregates.[<context>.<aggregate>].tenant`): the aggregate is in it, and a
 * caller of any tenant sends its commands there, as the gateway admits them; a cross-scope caller naming another
 * tenant fails the specification with the gateway's answer.
 *
 * [policy] is the aggregate's access policy, which a specification needs whenever the service registers one for the
 * aggregate: the kernel decides each command under it, on the claims of the command's caller (the anonymous caller for
 * a command without one), as a node's does, and a service caller is trusted. A model that declares access attributes
 * requires a [policy]: omitting it fails with the node's own refusal, since nothing is granted by omission. Without
 * one on a model that declares no access attributes, the default scope rule decides.
 *
 * The whole specification is one test; [aggregateSpecTests] makes the same specification a tree of tests instead.
 */
fun <S : Any> aggregateSpec(
    model: AggregateModel<S>,
    id: String = "aggregate-1",
    caller: Caller? = null,
    fixedTenant: String? = null,
    tenantId: String = fixedTenant ?: caller?.tenantId ?: DEFAULT_TENANT,
    start: Instant = DEFAULT_START,
    policy: AccessPolicy<S>? = null,
    block: AggregateSpec<S>.() -> Unit,
) {
    AggregateSpec(model, model.type.ref(tenantId, id), start).also { it.admits(caller, fixedTenant, policy) }.block()
}

/**
 * Specifies an aggregate's behaviour with default id, caller, tenant, start time and no access policy.
 *
 * Explicit 2-parameter overload so both `aggregateSpec(model) { ... }` and positional `aggregateSpec(model, block)`
 * resolve unambiguously.
 */
fun <S : Any> aggregateSpec(
    model: AggregateModel<S>,
    block: AggregateSpec<S>.() -> Unit,
) {
    aggregateSpec(model, id = "aggregate-1", block = block)
}

/**
 * The specification [aggregateSpec] runs, as a tree of tests for a JUnit `@TestFactory`: each
 * [AggregateSpec.whenCommand], [AggregateSpec.advanceTime] and [AggregateSpec.expectNothingDue] is a test of its own,
 * and each [AggregateSpec.fork] a container of the tests it runs, named by the fork. A failing check fails its own
 * test only: the specification goes on, so the other steps and forks still run and report on their own.
 *
 * ```kotlin
 * @TestFactory
 * fun order() = aggregateSpecTests(orderModel) {
 *     whenCommand(PlaceOrder(...)) {
 *         expectEventTypes(OrderPlaced::class)
 *         fork("paid") { whenCommand(PayOrder(...)) { expectEventTypes(OrderPaid::class) } }
 *         fork("cancelled") { whenCommand(CancelOrder(...)) { expectEventTypes(OrderCancelled::class) } }
 *     }
 * }
 * ```
 *
 * The specification runs as the tree is built, as 9.x's did; the tests report what each step found. An exception
 * outside a step (a [AggregateSpec.given] that cannot commit, say) ends its fork, or the specification, and is
 * reported as a failing test `Error`.
 */
fun <S : Any> aggregateSpecTests(
    model: AggregateModel<S>,
    id: String = "aggregate-1",
    caller: Caller? = null,
    fixedTenant: String? = null,
    tenantId: String = fixedTenant ?: caller?.tenantId ?: DEFAULT_TENANT,
    start: Instant = DEFAULT_START,
    policy: AccessPolicy<S>? = null,
    block: AggregateSpec<S>.() -> Unit,
): Stream<DynamicNode> {
    val tree = TestTree()
    val spec = AggregateSpec(model, model.type.ref(tenantId, id), start, tree)
        .also { it.admits(caller, fixedTenant, policy) }
    tree.run { spec.block() }
    return tree.nodes.stream()
}

/**
 * The specification [aggregateSpec] runs with default options, as a tree of tests for a JUnit `@TestFactory`.
 *
 * Explicit 2-parameter overload so both `aggregateSpecTests(model) { ... }` and positional
 * `aggregateSpecTests(model, block)` resolve unambiguously.
 */
fun <S : Any> aggregateSpecTests(
    model: AggregateModel<S>,
    block: AggregateSpec<S>.() -> Unit,
): Stream<DynamicNode> =
    aggregateSpecTests(model, id = "aggregate-1", block = block)

/**
 * Sends the specification's commands by [caller], with the type's [fixedTenant] when it has one: its aggregate must be
 * in that tenant, and its id one admission takes ([AggregateIds.refused]), as no command of the service reaches an
 * aggregate of another.
 */
private fun <S : Any> AggregateSpec<S>.admits(caller: Caller?, fixedTenant: String?, policy: AccessPolicy<S>?) {
    AggregateIds.refused(ref.id)?.let { refused ->
        throw IllegalArgumentException("Admission refuses the specification's aggregate id as malformed: $refused")
    }
    require(fixedTenant == null || ref.tenantId == fixedTenant) {
        "The type ${ref.type} is fixed to tenant $fixedTenant: its aggregate ${ref.id} is in it, not in ${ref.tenantId}."
    }
    this.caller = caller
    tenants = fixedTenant?.let { TenantPolicy.fixed(mapOf(ref.type to it)) } ?: TenantPolicy.CALLERS
    governedBy(policy)
}

/**
 * The tenant a specification's aggregates are in by default, the default tenant of a caller ([Caller.DEFAULT_TENANT]):
 * that of [aggregateSpec], [ScheduleSpec]'s instances and [ProcessorSpec.givenAggregate].
 */
const val DEFAULT_TENANT: String = Caller.DEFAULT_TENANT

/** Where the time of an [aggregateSpec] starts by default. */
val DEFAULT_START: Instant = Instant.parse("2026-01-01T00:00:00Z")

/** The id of the aggregate [AggregateSpec.givenReservation] gives a key to by default. */
const val ANOTHER_AGGREGATE: String = "another-aggregate"
