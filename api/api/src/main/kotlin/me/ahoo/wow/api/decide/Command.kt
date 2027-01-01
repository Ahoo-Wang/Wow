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

package me.ahoo.wow.api.decide

import me.ahoo.wow.api.aggregate.AggregateRef
import me.ahoo.wow.api.aggregate.Scope
import me.ahoo.wow.api.annotation.InternalWowApi
import me.ahoo.wow.api.annotation.Poko
import me.ahoo.wow.api.caller.Caller
import me.ahoo.wow.api.caller.Operator
import me.ahoo.wow.api.result.WaitPlan
import me.ahoo.wow.api.schedule.ScheduleContext

/**
 * An admitted command: who it targets and what it asks, with every fact decided once at admission and read-only
 * afterwards.
 *
 * [requestId] makes the command idempotent within its tenant and aggregate type: a second command with the same request
 * id to the same aggregate is never decided again, and one to another aggregate of the type is refused as a request id
 * reused, where the log's request key meets it (on MongoDB, within the first aggregate's partition, #8545); one to an
 * aggregate of another type is another request. [expectedVersion], when set, is the version the caller believes the
 * aggregate is at.
 *
 * [scope] and [headers] are what admission learned about the request: the caller's owner and space (from the
 * principal) and the request facts it chose to carry, such as the calling application. A
 * decide function reads them through [DecideScope.command]. The headers are written into the committed event stream,
 * so admission carries only request facts here; what serves only delivery, such as a trace id, travels as transport
 * metadata instead.
 *
 * [causation] links the command to the chain it belongs to; a command a user sends directly has none.
 *
 * [operator] is whose name the command and what it commits are recorded in: admission takes it from
 * the caller ([me.ahoo.wow.api.caller.Caller.toOperator]), null for an anonymous one; a command a saga derives, a
 * compensation and a scheduled command keep the root command's.
 *
 * [wait] is what the caller waits for before it is answered, by default until the snapshot holds the
 * commit. It stays on the node that took the command: only a wait context travels with it.
 *
 * [caller] is who sent it, as admission resolved them, acting in the tenant and scope the command names: the
 * aggregate's access policy compares its claims with the aggregate's access attributes before and after deciding.
 * It is Wow's own, never recorded: not in the stream, its headers, its operator or the audit. It travels with the
 * command to the node that decides it, through the cluster channel and the command topics. A command no caller sent
 * has none: a derived one ([causation]), or one a producer wrote on a command topic without one.
 *
 * [assigned] says that admission chose the aggregate id of a creation that named none ([AggregateRef.isAssigned]):
 * another attempt of the same request may have been given another id, so the request found committed on another
 * aggregate is this request's creation, not a request id reused there; and two attempts of it may hold one key, since
 * one of them commits at most. Admission sets it when it chooses the id, and
 * it travels with the command between nodes. A request to a port cannot set it; a record on a command topic, or a
 * forward to the internal port, carries it as its writer wrote it. A command marked wrongly is answered as a retry of
 * the stream its request committed, and only once its caller is found to reach that aggregate, as every retry is: what
 * its writer gets by naming that aggregate.
 *
 * Fields may be added: admission builds a command, and the test DSL builds one for a test; the
 * constructor is internal to Wow.
 */
@Poko
class Command<C : Any> @InternalWowApi constructor(
    val id: String,
    val requestId: String,
    val ref: AggregateRef,
    val body: C,
    val expectedVersion: Int? = null,
    val scope: Scope = Scope.NONE,
    val headers: Map<String, String> = emptyMap(),
    val causation: Causation? = null,
    val operator: Operator? = null,
    val wait: WaitPlan = WaitPlan.DEFAULT,
    @property:InternalWowApi
    val caller: Caller? = null,
    @property:InternalWowApi
    val assigned: Boolean = false,
    /**
     * An explicit decision timestamp (epoch milliseconds) for this single command invocation, set only by trusted
     * internal operational triggers (never from public requests or relayed caller commands). When set, the kernel
     * decides this command (and checks its schedule slot due time) at [decidedAt] instead of reading the node's clock,
     * while the event stream still commits at the node's clock (or its `@OccurredAt` time, up to the node's clock) so
     * physical commit times stay ordered with subsequent real-clock commands.
     */
    @property:InternalWowApi
    val decidedAt: Long? = null,
    /**
     * The append id of the commit that set the schedule this command is sent for, on a command a timer sends; null on
     * every other. The stream it commits, or the void that holds its request key, records it, so a repeat of the same
     * firing is told from a command of another history that came to the same request id: the second is refused, never
     * answered as the first's retry. Only a timer sets it: a command with a [caller] carries none.
     */
    @property:InternalWowApi
    val sourceAppendId: String? = null,
) {
    init {
        require(id.isNotBlank()) { "A command needs an id." }
        require(requestId.isNotBlank()) { "A command needs a request id." }
        require(expectedVersion == null || expectedVersion >= 0) { "An expected version is never negative." }
        require(sourceAppendId == null || sourceAppendId.isNotBlank()) { "A command's sourceAppendId is never blank." }
        require(sourceAppendId == null || caller == null) { "A command a caller sent has no sourceAppendId." }
    }

    /**
     * Which time of a schedule this command was sent for, read from its headers; null when it was not
     * sent by a schedule. Read once, when the command is built.
     */
    val schedule: ScheduleContext? = ScheduleContext.of(headers)

    /**
     * The caller this command records: in the aggregate's tenant ([ref]'s, not the operator's own, when the operator
     * acts in another through `Wow-Scope`), in the caller's acting scope (or the command's [scope] when no [caller] is
     * attached, such as a derived command), its subject the [operator]'s id (none for an anonymous command), with no
     * roles, policies or claims, which no fact keeps (`rolesKnown = false`, so an access policy that asks for a role
     * decides neither way). It is never a service identity, whatever its operator's id says,
     * and never acts across scopes. What a decide function reads the read side as:
     * `queries.of(scope.command.recordedCaller)` reads what the command's caller sees, in the tenant and scope the
     * caller acts in — including on an [me.ahoo.wow.api.aggregate.Ownership.TENANT] aggregate, where the command's own
     * [scope] drops the owner, and on an [me.ahoo.wow.api.aggregate.AggregateIdSource.OWNER] aggregate, where the
     * command's [scope] records the aggregate's id.
     *
     * Where that scope has no owner, it reaches the whole tenant ([Caller.tenantLevel]) only when the command's
     * [caller] reaches it ([Caller.reachesWholeTenant]), or when no [caller] is attached and the server's own code
     * derived the command ([causation]). Any other command without an owner records a caller that reads only what
     * records no owner.
     *
     * A command no end user sent, whose operator's id the framework reserves for its own (a service's own command, a
     * timer's or a job's, `service:` and `system:` in any letter case, [Caller.reservedPrefixOf]), records no subject:
     * it acts for no end user, and a caller that is no service carries no reserved subject, which the read side and
     * admission both refuse ([Caller.reservedSubjectRefusal], #7642). Its operator stays on the command and on the
     * events it commits.
     *
     * It is the same however the command came to be decided: admitted from a request, derived by a saga, taken from a
     * command topic, or decided again after a version conflict, so a decision that reads with it reads the same.
     */
    val recordedCaller: Caller
        get() {
            val acting = caller?.scope ?: scope
            val tenantLevel = acting.ownerId == null &&
                (caller?.reachesWholeTenant(acting) ?: (causation != null))
            return Caller.of(
                tenantId = ref.tenantId,
                scope = acting,
                subject = operator?.id?.takeUnless { Caller.reservedPrefixOf(it) != null },
                tenantLevel = tenantLevel,
                rolesKnown = false,
            )
        }

    /** This Command with the given fields replaced: Wow's own copy, left out of the ABI. */
    @InternalWowApi
    fun copyWith(
        id: String = this.id,
        requestId: String = this.requestId,
        ref: AggregateRef = this.ref,
        body: C = this.body,
        expectedVersion: Int? = this.expectedVersion,
        scope: Scope = this.scope,
        headers: Map<String, String> = this.headers,
        causation: Causation? = this.causation,
        operator: Operator? = this.operator,
        wait: WaitPlan = this.wait,
        caller: Caller? = this.caller,
        assigned: Boolean = this.assigned,
        decidedAt: Long? = this.decidedAt,
        sourceAppendId: String? = this.sourceAppendId,
    ): Command<C> = Command(
        id,
        requestId,
        ref,
        body,
        expectedVersion,
        scope,
        headers,
        causation,
        operator,
        wait,
        caller,
        assigned,
        decidedAt,
        sourceAppendId,
    )

    // A command is logged, so its text leaves out what a log must not hold: the caller, its claims with it, and the
    // body, named by its class alone, since it holds the command's write-only values and the domain's data.
    override fun toString(): String =
        "Command(id=$id, requestId=$requestId, ref=$ref, body=${body.javaClass.name}, expectedVersion=$expectedVersion, " +
            "scope=$scope, headers=$headers, causation=$causation, operator=$operator, wait=$wait, assigned=$assigned)"
}
