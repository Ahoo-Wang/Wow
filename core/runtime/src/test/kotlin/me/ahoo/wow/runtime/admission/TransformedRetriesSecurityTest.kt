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
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.aggregate.Creation
import me.ahoo.wow.api.aggregate.Scope
import me.ahoo.wow.api.caller.Caller
import me.ahoo.wow.api.caller.TargetScope
import me.ahoo.wow.api.result.CommandResult
import me.ahoo.wow.api.result.FrameworkCodes
import me.ahoo.wow.api.result.Hop
import me.ahoo.wow.api.result.Stage
import me.ahoo.wow.api.result.WaitPlan
import me.ahoo.wow.kernel.WritePolicies
import me.ahoo.wow.runtime.wait.ResultCodes
import me.ahoo.wow.spi.auth.Authorization
import me.ahoo.wow.spi.log.EventLog
import me.ahoo.wow.spi.log.EventStreamRecord
import me.ahoo.wow.spi.log.RequestLookup
import me.ahoo.wow.spi.tenant.TenantPolicy
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.MethodSource
import java.util.concurrent.CopyOnWriteArrayList

/**
 * What a retry its [CommandTransformer] changed must not tell (#10876): that a request id a caller names has committed,
 * when the caller may not hear it. A request admission refuses before it transforms it is looked up nowhere. One whose
 * commit is found is told of it only once its caller is admitted to the commit's aggregate type, the authorizer allows
 * it the command that committed, on the aggregate it committed on, and the kernel would answer it there. Otherwise what
 * the transformer, the authorizer, a validator or the aggregate that committed refuses it is what an unused request id
 * gets, compared whole but for the ids and the time of its own request; where an unused one would be carried out, or go
 * on to another aggregate, it is refused at admission as not found, and tells no more than that the id was used. That
 * the rightful sender is answered is [TransformedRetriesTest]'s.
 */
class TransformedRetriesSecurityTest : TransformedRetryFixtures() {
    private val elsewhere = beside("a", samePartition = false)

    /** What a transformer that finds the committed aggregate no more refuses, whichever way it does. */
    private val refusals = listOf(rejecting, toEdit(null))

    private fun CommandResult.told() = copyWith(commandId = "c", requestId = "r", correlationId = "c", signalTime = 0L)

    /** What [request] is answered under [USED], a committed request id: word for word what it is under an unused one. */
    private suspend fun CommandGateway.toldNothing(request: (String) -> ServerCommandRequest): String {
        val unused = execute(request("r-unused"))
        execute(request(USED)).told().assert().isEqualTo(unused.told())
        unused.status.assert().isEqualTo(CommandResult.Status.REJECTED)
        decided.assert().isEmpty()
        return unused.error!!.code
    }

    /** Alice's request [USED], which names [named], committed on `a`; an account of hers beside it. */
    private suspend fun committed(
        log: EventLog,
        policies: WritePolicies = WritePolicies.NONE,
        by: Caller = alice,
        named: String? = null,
    ) {
        val gateway = gateway(log, policies = policies)
        gateway.opened("a", by)
        gateway.opened(elsewhere, by)
        finding = toEdit("a")
        succeeded(gateway.execute(request(aggregateId = named, caller = by)))
        decided.clear()
    }

    /**
     * What [caller] is answered under [USED], naming [named], while its transformer finds an account it may change:
     * neither the commit on `a`, whose name it is not told, nor a second one.
     */
    private suspend fun CommandGateway.assertWithheld(log: EventLog, caller: Caller = alice, named: String? = null) {
        finding = toEdit(elsewhere)
        val result = execute(request(aggregateId = named, caller = caller))
        result.status.assert().describedAs(result.toString()).isEqualTo(CommandResult.Status.REJECTED)
        result.error!!.code.assert().isEqualTo(FrameworkCodes.AGGREGATE_NOT_FOUND)
        result.duplicate.assert().isFalse()
        result.version.assert().isNull()
        result.ref.assert().isEqualTo(ref(elsewhere))
        result.error!!.message.assert().isEqualTo("${ref(elsewhere)} does not exist.")
        log.versionOf(elsewhere).assert().isEqualTo(1)
        decided.assert().isEmpty()
    }

    // Refused before the transformer runs: looked up nowhere.

    @Test
    fun `what admission refuses before it transforms a request tells nothing of a commit, and looks nothing up`():
        Unit = runBlocking {
        val log = PartitionKeyedLog(PARTITIONS)
        committed(log)
        val reads = AdmissionReads(log)
        val refusingInput = CommandAuthorizer { _, action ->
            if (action.commandIs<Put>()) Authorization.Denied("Closed.") else Authorization.Allowed
        }
        val gateway = gateway(log, reads)
        (refusals + toEdit(elsewhere)).forEach {
            finding = it
            gateway(log, reads, refusingInput).toldNothing(::request)
                .assert().isEqualTo(FrameworkCodes.AUTH_FORBIDDEN)
            gateway.toldNothing { id -> request(id).copyWith(tenantId = "globex") }
                .assert().isEqualTo(FrameworkCodes.COMMAND_MALFORMED)
            gateway.toldNothing { id -> request(id).copyWith(targetScope = TargetScope(scope = Scope("bob"))) }
                .assert().isEqualTo(FrameworkCodes.AUTH_FORBIDDEN)
            gateway.toldNothing { id -> request(id, body = "[]") }
                .assert().isEqualTo(FrameworkCodes.COMMAND_MALFORMED)
            gateway.toldNothing { id -> request(id, aggregateId = "a".repeat(257)) }
                .assert().isEqualTo(FrameworkCodes.COMMAND_MALFORMED)
            gateway.toldNothing { id -> request(id, caller = Caller(TENANT, subject = "service:forged")) }
                .assert().isEqualTo(FrameworkCodes.AUTH_FORBIDDEN)
        }
        reads.lookups.assert().isEmpty()
    }

    /** The header by which a retry is known is the framework's: no request sets it, whichever port it comes through. */
    @Test
    fun `a request that names itself the retry of another is malformed, and looks nothing up`(): Unit = runBlocking {
        val log = PartitionKeyedLog(PARTITIONS)
        committed(log)
        val reads = AdmissionReads(log)
        val names = listOf(
            "wow.transformed-from",
            "Wow.Transformed-From",
            "wow.transformed-from-id",
            "wow.transformed-assigned",
        )
        names.forEach { header ->
            gateway(log, reads).toldNothing { id ->
                request(id, "Edit", elsewhere).copyWith(headers = mapOf(header to put.name))
            }.assert().isEqualTo(FrameworkCodes.COMMAND_MALFORMED)
        }
        reads.lookups.assert().isEmpty()
    }

    // The gates before a commit is told.

    @ParameterizedTest
    @MethodSource("logs")
    fun `who the authorizer refuses the aggregate that committed is told nothing of the commit`(log: EventLog): Unit =
        runBlocking {
            committed(log)
            // Moved to another desk: alice may not touch `a` any more, though it is hers still.
            val gateway = gateway(log, authorizer = { _, action ->
                if (action.ref.id == "a") Authorization.Denied("Moved to another desk.") else Authorization.Allowed
            })
            refusals.map {
                finding = it
                gateway.toldNothing(::request)
            }.assert().containsExactly("$CONTEXT.account.no-such-name", FrameworkCodes.AGGREGATE_NOT_FOUND)
            gateway.assertWithheld(log)
        }

    @ParameterizedTest
    @MethodSource("logs")
    fun `who the authorizer refuses the command that committed is told nothing of the commit`(log: EventLog): Unit =
        runBlocking {
            committed(log)
            val gateway = gateway(log, authorizer = { _, action ->
                if (action.commandIs<Edit>()) Authorization.Denied("Read only.") else Authorization.Allowed
            })
            finding = rejecting
            gateway.toldNothing(::request).assert().isEqualTo("$CONTEXT.account.no-such-name")
            // The present target's own refusal, as before.
            finding = toEdit(elsewhere)
            gateway.toldNothing(::request).assert().isEqualTo(FrameworkCodes.AUTH_FORBIDDEN)
        }

    @ParameterizedTest
    @MethodSource("logs")
    fun `a caller out of the scope of the aggregate that committed is told nothing of the commit`(log: EventLog): Unit =
        runBlocking {
            committed(log)
            val gateway = gateway(log)
            refusals.map {
                finding = it
                gateway.toldNothing { id -> request(id, caller = bob) }
            }.assert().containsExactly("$CONTEXT.account.no-such-name", FrameworkCodes.AGGREGATE_NOT_FOUND)
            gateway.assertWithheld(log, bob)
        }

    @ParameterizedTest
    @MethodSource("logs")
    fun `a caller the access policy keeps from the aggregate that committed is told nothing of the commit`(
        log: EventLog,
    ): Unit = runBlocking {
        val clerks = accessPolicy(Account::class.java) {
            read { caller -> if ("clerk" in caller.roles) allowAll() else denyAll() }
            write { allowAll() }
        }
        val policies = WritePolicies { type -> clerks.takeIf { type == account.type } }
        val clerk = Caller.of(TENANT, Scope("alice", "home"), "clara", roles = listOf("clerk"))
        committed(log, policies, by = clerk)
        val gateway = gateway(log, policies = policies)

        // In the scope of the account, and no clerk.
        refusals.map {
            finding = it
            gateway.toldNothing(::request)
        }.assert().containsExactly("$CONTEXT.account.no-such-name", FrameworkCodes.AGGREGATE_NOT_FOUND)
        gateway.assertWithheld(log)
        finding = rejecting
        gateway.execute(request(caller = clerk)).duplicate.assert().isTrue()
    }

    @ParameterizedTest
    @MethodSource("logs")
    fun `a caller told nothing is refused as the present aggregate refuses it, by its validators too`(
        log: EventLog,
    ): Unit = runBlocking {
        committed(log)
        // The validators' refusal looks the request up again (#10852): the authorizer's word on `a` holds there too.
        val gateway = gateway(
            log,
            authorizer = { _, action ->
                if (action.ref.id == "a") Authorization.Denied("Moved to another desk.") else Authorization.Allowed
            },
            validators = listOf(CommandValidator { listOf(RefusingLater.VIOLATION) }),
        )
        listOf(elsewhere, beside("a", samePartition = true)).forEach {
            finding = toEdit(it)
            gateway.toldNothing(::request).assert().isEqualTo(FrameworkCodes.COMMAND_INVALID)
        }
    }

    /** Alice may no longer touch `a`, though it is hers still. */
    private val movedDesk = CommandAuthorizer { _, action ->
        if (action.ref.id == "a") Authorization.Denied("Moved to another desk.") else Authorization.Allowed
    }

    /** The first attempt was moved off the aggregate the request names, and the retry is left on it. */
    @ParameterizedTest
    @MethodSource("logs")
    fun `who the authorizer refuses the aggregate that committed is told nothing on the one its request names`(
        log: EventLog,
    ): Unit = runBlocking {
        committed(log, named = elsewhere)
        gateway(log, authorizer = movedDesk).assertWithheld(log, named = elsewhere)
        // Its validators' refusal tells nothing either.
        val refusing = listOf(CommandValidator { listOf(RefusingLater.VIOLATION) })
        gateway(log, authorizer = movedDesk, validators = refusing).toldNothing { request(it, aggregateId = elsewhere) }
            .assert().isEqualTo(FrameworkCodes.COMMAND_INVALID)
        // Nor does the authorizer's of the aggregate it names, or of the command it becomes there.
        gateway(log, authorizer = { _, action ->
            if (action.ref.id == elsewhere) Authorization.Denied("Not this one.") else Authorization.Allowed
        }).toldNothing { request(it, aggregateId = elsewhere) }.assert().isEqualTo(FrameworkCodes.AUTH_FORBIDDEN)
        gateway(log, authorizer = { _, action ->
            if (action.commandIs<Edit>()) Authorization.Denied("Read only.") else Authorization.Allowed
        }).toldNothing { request(it, aggregateId = elsewhere) }.assert().isEqualTo(FrameworkCodes.AUTH_FORBIDDEN)
        log.versionOf(elsewhere).assert().isEqualTo(1)
    }

    /** The retry goes to the very aggregate that committed: the kernel refuses it there as under any request id. */
    @ParameterizedTest
    @MethodSource("logs")
    fun `a caller out of the scope of the aggregate its request goes to again is told nothing of the commit on it`(
        log: EventLog,
    ): Unit = runBlocking {
        committed(log, named = "a")
        finding = toEdit("a")
        gateway(log).toldNothing { request(it, aggregateId = "a", caller = bob) }
            .assert().isEqualTo(FrameworkCodes.AGGREGATE_NOT_FOUND)
        gateway(log, validators = listOf(CommandValidator { listOf(RefusingLater.VIOLATION) }))
            .toldNothing { request(it, aggregateId = "a", caller = bob) }
            .assert().isEqualTo(FrameworkCodes.COMMAND_INVALID)
    }

    @ParameterizedTest
    @MethodSource("logs")
    fun `a caller out of the scope of the aggregate found for it again is told nothing of the commit on it`(
        log: EventLog,
    ): Unit = runBlocking {
        committed(log)
        finding = toEdit("a")
        gateway(log).toldNothing { request(it, caller = bob) }
            .assert().isEqualTo(FrameworkCodes.AGGREGATE_NOT_FOUND)
    }

    /** The kernel would answer it there without the authorizer's word on the command that committed. */
    @ParameterizedTest
    @MethodSource("logs")
    fun `who the authorizer refuses the command that committed is told nothing by another command on its aggregate`(
        log: EventLog,
    ): Unit = runBlocking {
        committed(log, named = "a")
        finding = { CommandTarget(guard, Guard("savings"), it.aggregateId, it.headers) }
        val result = gateway(log, authorizer = { _, action ->
            if (action.commandIs<Edit>()) Authorization.Denied("Read only.") else Authorization.Allowed
        }).execute(request(aggregateId = "a"))
        result.status.assert().describedAs(result.toString()).isEqualTo(CommandResult.Status.REJECTED)
        result.error!!.code.assert().isEqualTo(FrameworkCodes.AGGREGATE_NOT_FOUND)
        result.duplicate.assert().isFalse()
        result.version.assert().isNull()
        decided.assert().isEmpty()
    }

    @Test
    fun `the authorizer is asked once about a retry that stays the command and the aggregate it names`(): Unit =
        runBlocking {
            val log = PartitionKeyedLog(PARTITIONS)
            val actions = CopyOnWriteArrayList<CommandAction>()
            val gateway = gateway(log, inputs = listOf(put, drop, edit), authorizer = { _, action ->
                actions += action
                Authorization.Allowed
            })
            gateway.opened("a")
            finding = toEdit("a")
            val first = succeeded(gateway.execute(request(command = "Edit", aggregateId = "a")))
            actions.clear()

            gateway.execute(request(command = "Edit", aggregateId = "a")).assertDuplicateOf(first)

            actions.assert().containsExactly(CommandAction(edit, ref("a"), alice.scope, Creation.NONE))
        }

    @Test
    fun `the authorizer is asked about the command and the aggregate that committed`(): Unit = runBlocking {
        val log = PartitionKeyedLog(PARTITIONS)
        committed(log)
        val actions = CopyOnWriteArrayList<CommandAction>()
        val gateway = gateway(log, authorizer = { _, action ->
            actions += action
            Authorization.Allowed
        })
        finding = { CommandTarget(open, Open("again"), null, it.headers) }

        gateway.execute(request()).duplicate.assert().isTrue()

        actions.assert().containsExactly(
            CommandAction(put, ref(CommandGateway.UNADDRESSED), alice.scope, Creation.NONE),
            CommandAction(edit, ref("a"), alice.scope, Creation.NONE),
        )
    }

    /** A rule on who names the ids of new accounts: a creation is allowed only while it names none. */
    private val serviceNames = CommandAuthorizer { _, action ->
        val named = action.creation != Creation.NONE && action.ref.id != CommandGateway.UNADDRESSED
        if (named) Authorization.Denied("The service names its accounts.") else Authorization.Allowed
    }

    private fun toOpen(id: String?): (CommandInput) -> CommandTarget =
        { CommandTarget(open, Open("savings"), id, it.headers) }

    /**
     * A creation admission gave its id was authorized without one, and so is its retry, whatever its transformer makes of
     * it by now: a rule on who names ids refuses no retry.
     */
    @ParameterizedTest
    @MethodSource("logs")
    fun `the retry of a creation admission named is authorized as its first was, still left to admission`(
        log: EventLog,
    ): Unit = runBlocking { assertAnsweredByCreation(log) { toOpen(null) } }

    @ParameterizedTest
    @MethodSource("logs")
    fun `the retry of a creation admission named is authorized as its first was, now an upsert's edit of it`(
        log: EventLog,
    ): Unit = runBlocking { assertAnsweredByCreation(log, ::toEdit) }

    @ParameterizedTest
    @MethodSource("logs")
    fun `the retry of a creation admission named is authorized as its first was, now rejected as its name is taken`(
        log: EventLog,
    ): Unit = runBlocking { assertAnsweredByCreation(log) { rejecting } }

    private suspend fun assertAnsweredByCreation(log: EventLog, now: (String) -> (CommandInput) -> CommandTarget) {
        val gateway = gateway(log, authorizer = serviceNames)
        finding = toOpen(null)
        val first = succeeded(gateway.execute(request()))
        finding = now(first.ref.id)
        val retried = gateway.execute(request())
        retried.assertDuplicateOf(first)
        retried.function.name.assert().isEqualTo("Open")
        log.versionOf(first.ref.id).assert().isEqualTo(1)
        decided.assert().containsExactly("Open")
    }

    /**
     * An id the transformer named itself was authorized as named, and its retry is held to that: never asked about as
     * one admission gave, though its transformer leaves the id to admission by now.
     */
    @ParameterizedTest
    @MethodSource("logs")
    fun `the retry of a creation its transformer named is authorized on that aggregate, whatever it becomes`(
        log: EventLog,
    ): Unit = runBlocking {
        finding = toOpen("explicit-id")
        succeeded(gateway(log).execute(request()))
        decided.clear()

        // The rule came later: who may name an account's id is no more this caller.
        val gateway = gateway(log, authorizer = serviceNames)
        finding = rejecting
        gateway.toldNothing(::request).assert().isEqualTo("$CONTEXT.account.no-such-name")
        listOf(toEdit("explicit-id"), toOpen(null)).forEach {
            finding = it
            val refused = gateway.execute(request())
            refused.status.assert().describedAs(refused.toString()).isEqualTo(CommandResult.Status.REJECTED)
            refused.error!!.code.assert().isEqualTo(FrameworkCodes.AGGREGATE_NOT_FOUND)
            refused.duplicate.assert().isFalse()
            refused.version.assert().isNull()
        }
        log.versionOf("explicit-id").assert().isEqualTo(1)
        decided.assert().isEmpty()
    }

    /** A command that creates nothing by now was never authorized without an aggregate: it is asked about on its own. */
    @Test
    fun `a commit recorded as named by admission is asked about on its aggregate once its command creates none`(): Unit =
        runBlocking {
            val log = PartitionKeyedLog(PARTITIONS)
            committed(log)
            val recorded = object : EventLog by log {
                override suspend fun findByRequestId(
                    type: AggregateType,
                    tenantId: String,
                    requestId: String,
                ): RequestLookup? = (log.findByRequestId(type, tenantId, requestId) as? EventStreamRecord)
                    ?.let { it.copyWith(headers = it.headers + ("wow.transformed-assigned" to "true")) }
            }
            finding = rejecting
            gateway(log, recorded, authorizer = movedDesk).toldNothing(::request)
                .assert().isEqualTo("$CONTEXT.account.no-such-name")
            gateway(log, recorded).execute(request()).duplicate.assert().isTrue()
        }

    /** As for every used request id, no transformer needed: the kernel says no more than that there is nothing. */
    @ParameterizedTest
    @MethodSource("logs")
    fun `a creation on an aggregate out of the caller's reach is not found under a used request id, else forbidden`(
        log: EventLog,
    ): Unit = runBlocking {
        finding = { CommandTarget(post, Post("savings"), "l-1", it.headers) }
        succeeded(gateway(log).execute(request()))
        decided.clear()
        suspend fun code(requestId: String) = gateway(log).execute(request(requestId, caller = bob)).error!!.code
        code(USED).assert().isEqualTo(FrameworkCodes.AGGREGATE_NOT_FOUND)
        code("r-unused").assert().isEqualTo(FrameworkCodes.AGGREGATE_FORBIDDEN)
        decided.assert().isEmpty()
    }

    /** What the log holds of a creation: whether admission gave its id. The name is stored, so it is written out here. */
    @Test
    fun `a stream records that admission named its aggregate, and nothing when its transformer did`(): Unit =
        runBlocking {
            val log = PartitionKeyedLog(PARTITIONS)
            val gateway = gateway(log)
            suspend fun assigned(id: String?, requestId: String): String? {
                finding = toOpen(id)
                succeeded(gateway.execute(request(requestId)))
                val stream = log.findByRequestId(account.type, TENANT, requestId) as EventStreamRecord
                return stream.headers["wow.transformed-assigned"]
            }
            assigned(null, "r-assigned").assert().isEqualTo("true")
            assigned("explicit-id", "r-named").assert().isNull()
        }

    /** A creation the transformer leaves to admission has no aggregate a refusal could name, nor names the placeholder. */
    @ParameterizedTest
    @MethodSource("logs")
    fun `a commit withheld from a creation without an id is refused without an id, and creates nothing`(
        log: EventLog,
    ): Unit = runBlocking {
        committed(log)
        val reads = AdmissionReads(log)
        finding = toOpen(null)
        val refused = gateway(log, reads, authorizer = movedDesk).execute(request())
        refused.status.assert().describedAs(refused.toString()).isEqualTo(CommandResult.Status.REJECTED)
        refused.error!!.code.assert().isEqualTo(FrameworkCodes.AGGREGATE_NOT_FOUND)
        refused.error!!.message.assert().isEqualTo("No $CONTEXT.account is found for Open.")
        refused.duplicate.assert().isFalse()
        decided.assert().isEmpty()
        reads.claims.assert().isEmpty()
    }

    /**
     * What tells a withheld commit from an unused request id, and why it stays: a refusal at admission settles nothing,
     * so a sender whose own request it was keeps its id. At COMMITTED it would take a new one, and commit again on the
     * aggregate its transformer finds now. A caller learns that the request id was used, as from any refusal of a used
     * one on an aggregate it may change, and nothing of the commit.
     */
    @ParameterizedTest
    @MethodSource("logs")
    fun `a withheld commit is refused at admission, whatever its plan waits for, so its sender keeps the request id`(
        log: EventLog,
    ): Unit = runBlocking {
        committed(log)
        finding = toEdit(elsewhere)
        listOf(WaitPlan.COMMITTED, WaitPlan.of(Hop.accepted())).forEach { plan ->
            val refused = gateway(log, authorizer = movedDesk).execute(request(wait = plan))
            refused.status.assert().describedAs(refused.toString()).isEqualTo(CommandResult.Status.REJECTED)
            refused.error!!.code.assert().isEqualTo(FrameworkCodes.AGGREGATE_NOT_FOUND)
            refused.hop.stage.assert().isEqualTo(Stage.ACCEPTED)
        }
        log.versionOf(elsewhere).assert().isEqualTo(1)
        decided.assert().isEmpty()
    }

    /** The ledgers are the platform's: a caller of another tenant is not admitted to them, so they are not read. */
    @Test
    fun `a type the caller is not admitted to is looked up for no transformer's rejection`(): Unit = runBlocking {
        val log = PartitionKeyedLog(PARTITIONS)
        committed(log)
        val tenants = TenantPolicy { type: AggregateType ->
            Caller.PLATFORM_TENANT.takeIf { type == ledger.type }
        }
        val reads = AdmissionReads(log)
        val gateway = gateway(log, reads, tenants = tenants)
        finding = rejecting
        gateway.execute(request("r-unused")).error!!.code.assert().isEqualTo("$CONTEXT.account.no-such-name")
        reads.types.assert().containsExactly(account.type)
        // Nor for a target there, which is refused as before.
        finding = { CommandTarget(post, Post("savings"), "l-1", it.headers) }
        gateway.toldNothing(::request).assert().isEqualTo(FrameworkCodes.AUTH_FORBIDDEN)
        reads.types.assert().containsExactly(account.type)
    }

    @Test
    fun `a rejection's lookups begin with the input's own type and end at the commit found`(): Unit = runBlocking {
        val log = PartitionKeyedLog(PARTITIONS)
        committed(log)
        val reads = AdmissionReads(log)
        val gateway = gateway(log, reads)
        finding = rejecting
        gateway.execute(request()).duplicate.assert().isTrue()
        reads.types.assert().containsExactly(account.type)
        reads.types.clear()
        gateway.execute(request("r-unused"))
        reads.types.assert().containsExactly(account.type, ledger.type)
        reads.inPartition.assert().isEmpty()
    }

    /**
     * The command that committed is one the model has no more, so the authorizer cannot be asked about it: its sender is
     * told that this cannot be decided, and nobody else is told anything.
     */
    @Test
    fun `a commit of a command removed since is told nobody, and its sender that the outcome is unknown`(): Unit =
        runBlocking {
            val log = PartitionKeyedLog(PARTITIONS)
            committed(log)
            val removed = object : EventLog by log {
                override suspend fun findByRequestId(
                    type: AggregateType,
                    tenantId: String,
                    requestId: String,
                ): RequestLookup? = (log.findByRequestId(type, tenantId, requestId) as? EventStreamRecord)
                    ?.copyWith(commandType = "$CONTEXT.account.Gone")
            }
            val gateway = gateway(log, removed)
            finding = rejecting
            gateway.toldNothing { id -> request(id, caller = bob) }.assert().isEqualTo("$CONTEXT.account.no-such-name")
            val unknown = gateway.execute(request())
            unknown.status.assert().isEqualTo(CommandResult.Status.FAILED)
            unknown.error!!.code.assert().isEqualTo(ResultCodes.UNKNOWN)
            unknown.error!!.message.assert().doesNotContain("Gone")
        }
}
