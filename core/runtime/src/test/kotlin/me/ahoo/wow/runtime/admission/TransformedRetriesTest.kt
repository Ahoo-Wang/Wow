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

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateRef
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.aggregate.Scope
import me.ahoo.wow.api.caller.Caller
import me.ahoo.wow.api.decide.Causation
import me.ahoo.wow.api.lifecycle.TransferOwner
import me.ahoo.wow.api.result.CommandResult
import me.ahoo.wow.api.result.FrameworkCodes
import me.ahoo.wow.api.result.FunctionInfo
import me.ahoo.wow.api.result.FunctionKind
import me.ahoo.wow.api.result.Hop
import me.ahoo.wow.api.result.Stage
import me.ahoo.wow.api.result.TransformedFrom
import me.ahoo.wow.api.result.WaitPlan
import me.ahoo.wow.kernel.Kernel
import me.ahoo.wow.kernel.SourceCommitConflictException
import me.ahoo.wow.kernel.memory.InMemoryEventLog
import me.ahoo.wow.runtime.wait.StreamedWait
import me.ahoo.wow.runtime.wait.SubscriptionDirectory
import me.ahoo.wow.spi.log.EventLog
import me.ahoo.wow.spi.log.EventStreamRecord
import me.ahoo.wow.spi.log.RequestLookup
import me.ahoo.wow.spi.wait.Origin
import me.ahoo.wow.spi.wait.WaitContext
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.MethodSource
import kotlin.time.Duration.Companion.minutes

/**
 * #10876: a request that committed, sent again once its [CommandTransformer] makes something else of it, since its
 * first attempt changed what the transformer reads. It is answered by the commit the log holds, whatever the
 * transformer makes of it now, on a log keyed per type and on one keyed per partition; a request id reused for
 * something else is refused as before. Who gets no such answer is [TransformedRetriesSecurityTest]'s.
 */
class TransformedRetriesTest : TransformedRetryFixtures() {
    // The five cases.

    @ParameterizedTest
    @MethodSource("logs")
    fun `a retry whose name moved to another aggregate of the partition is answered by the first commit`(
        log: EventLog,
    ): Unit = runBlocking { assertMoved(log, samePartition = true) }

    @ParameterizedTest
    @MethodSource("logs")
    fun `a retry whose name moved to an aggregate of another partition is answered by the first commit`(
        log: EventLog,
    ): Unit = runBlocking { assertMoved(log, samePartition = false) }

    private suspend fun assertMoved(log: EventLog, samePartition: Boolean, named: String? = null) {
        val gateway = gateway(log)
        val b = beside("a", samePartition)
        gateway.opened("a")
        gateway.opened(b)
        finding = toEdit("a")
        val first = succeeded(gateway.execute(request(aggregateId = named)))

        finding = toEdit(b)
        val retried = gateway.execute(request(aggregateId = named))

        retried.assertDuplicateOf(first)
        retried.transformedFrom.assert().isEqualTo(TransformedFrom(put.name, named))
        log.versionOf("a").assert().isEqualTo(2)
        log.versionOf(b).assert().isEqualTo(1)
        decided.assert().containsExactly("Edit")
    }

    @ParameterizedTest
    @MethodSource("logs")
    fun `a retry of an upsert that created its aggregate is answered by the creation, not refused as another command`(
        log: EventLog,
    ): Unit = runBlocking {
        val gateway = gateway(log)
        finding = { CommandTarget(open, Open("savings"), null, it.headers) }
        val first = succeeded(gateway.execute(request()))

        finding = toEdit(first.ref.id)
        val retried = gateway.execute(request())

        retried.assertDuplicateOf(first)
        // What committed was the creation: the retry's own command never ran.
        retried.function.name.assert().isEqualTo("Open")
        log.versionOf(first.ref.id).assert().isEqualTo(1)
        decided.assert().containsExactly("Open")
    }

    @ParameterizedTest
    @MethodSource("logs")
    fun `a retry whose name no aggregate holds any more is answered by the first commit, not as not found`(
        log: EventLog,
    ): Unit = runBlocking {
        val gateway = gateway(log)
        gateway.opened("a")
        finding = toEdit("a")
        val first = succeeded(gateway.execute(request()))

        finding = toEdit(null)
        gateway.execute(request()).assertDuplicateOf(first)
        decided.assert().containsExactly("Edit")
    }

    @ParameterizedTest
    @MethodSource("logs")
    fun `a retry its transformer rejects by now is answered by the first commit, whatever type it went to`(
        log: EventLog,
    ): Unit = runBlocking {
        val gateway = gateway(log)
        gateway.opened("a")
        finding = toEdit("a")
        val first = succeeded(gateway.execute(request()))
        finding = { CommandTarget(post, Post("savings"), "l-1", it.headers) }
        val posted = succeeded(gateway.execute(request("r-post")))

        finding = rejecting
        gateway.execute(request()).assertDuplicateOf(first)
        gateway.execute(request("r-post")).assertDuplicateOf(posted)
        decided.assert().containsExactly("Edit", "Post")
    }

    @ParameterizedTest
    @MethodSource("logs")
    fun `a retry that names an aggregate its transformer moved is answered by the first commit`(log: EventLog): Unit =
        runBlocking {
            assertMoved(log, samePartition = true, named = "old-name")
        }

    @ParameterizedTest
    @MethodSource("logs")
    fun `a retry that names an aggregate its transformer moved to another partition is answered by the first commit`(
        log: EventLog,
    ): Unit = runBlocking { assertMoved(log, samePartition = false, named = "old-name") }

    /** The transformer moved the first attempt off the aggregate the request names, and leaves the retry on it. */
    @ParameterizedTest
    @MethodSource("logs")
    fun `a retry its transformer now leaves on the aggregate it names is answered by the commit it moved before`(
        log: EventLog,
    ): Unit = runBlocking { assertMoved(log, samePartition = true, named = beside("a", samePartition = true)) }

    @ParameterizedTest
    @MethodSource("logs")
    fun `a retry left on the aggregate it names is answered by the commit in another partition, and commits nothing`(
        log: EventLog,
    ): Unit = runBlocking { assertMoved(log, samePartition = false, named = beside("a", samePartition = false)) }

    /** The kernel knows the command by its input, wherever its request key meets the first attempt. */
    @ParameterizedTest
    @MethodSource("logs")
    fun `a retry that names its aggregate and becomes another command on it is answered by the first commit`(
        log: EventLog,
    ): Unit = runBlocking {
        val gateway = gateway(log)
        finding = { CommandTarget(open, Open("savings"), it.aggregateId, it.headers) }
        val first = succeeded(gateway.execute(request(aggregateId = "a")))

        finding = { CommandTarget(edit, Edit("edited"), it.aggregateId, it.headers) }
        gateway.execute(request(aggregateId = "a")).assertDuplicateOf(first)
        log.versionOf("a").assert().isEqualTo(1)
    }

    // The controls.

    @ParameterizedTest
    @MethodSource("logs")
    fun `a retry its transformer sends to the same aggregate is answered as a duplicate`(log: EventLog): Unit =
        runBlocking {
            val gateway = gateway(log)
            gateway.opened("a")
            finding = toEdit("a")
            val first = succeeded(gateway.execute(request()))
            val named = succeeded(gateway.execute(request("r-named", aggregateId = "a")))
            finding = { CommandTarget(open, Open("savings"), null, it.headers) }
            val created = succeeded(gateway.execute(request("r-open")))
            gateway.execute(request("r-open")).assertDuplicateOf(created)

            finding = toEdit("a")
            gateway.execute(request()).assertDuplicateOf(first)
            gateway.execute(request("r-named", aggregateId = "a")).assertDuplicateOf(named)
            decided.assert().containsExactly("Edit", "Edit", "Open")
        }

    @ParameterizedTest
    @MethodSource("logs")
    fun `a request id its caller sends to another aggregate is refused as reused`(log: EventLog): Unit = runBlocking {
        val gateway = gateway(log)
        val b = beside("a", samePartition = true)
        gateway.opened("a")
        gateway.opened(b)
        finding = { CommandTarget(edit, Edit("edited"), it.aggregateId, it.headers) }
        succeeded(gateway.execute(request(aggregateId = "a")))

        gateway.execute(request(aggregateId = b)).assertReused()
        // Nor when the transformer moved the first: the caller itself names another.
        finding = toEdit("a")
        succeeded(gateway.execute(request("r-moved", aggregateId = "old-name")))
        finding = toEdit(b)
        gateway.execute(request("r-moved", aggregateId = "other-name")).assertReused()
        gateway.execute(request("r-moved")).assertReused()
        log.versionOf(b).assert().isEqualTo(1)
    }

    /** Bodies are not compared, as for every command: a request that names its target in its body alone names none. */
    @ParameterizedTest
    @MethodSource("logs")
    fun `two requests of one input that name two targets in their bodies under one request id are one request`(
        log: EventLog,
    ): Unit = runBlocking {
        val gateway = gateway(log)
        val b = beside("a", samePartition = false)
        gateway.opened("a")
        gateway.opened(b)
        finding = { CommandTarget(edit, Edit("edited"), (it.body as Put).name, it.headers) }
        val first = succeeded(gateway.execute(request(body = """{"name":"a"}""")))

        gateway.execute(request(body = """{"name":"$b"}""")).assertDuplicateOf(first)
        log.versionOf(b).assert().isEqualTo(1)
        decided.assert().containsExactly("Edit")
    }

    @ParameterizedTest
    @MethodSource("logs")
    fun `a request id another input used is refused as reused`(log: EventLog): Unit = runBlocking {
        val gateway = gateway(log)
        val b = beside("a", samePartition = true)
        gateway.opened("a")
        gateway.opened(b)
        finding = toEdit("a")
        succeeded(gateway.execute(request()))

        finding = toEdit(b)
        gateway.execute(request(command = "Drop")).assertReused()
        // Nor is a command no transformer took its retry.
        gateway.execute(request(command = "Edit", aggregateId = b)).assertReused()
        // Nor another input that names the very aggregate that committed, and becomes another command on it.
        finding = { CommandTarget(guard, Guard("savings"), it.aggregateId, it.headers) }
        gateway.execute(request(command = "Drop", aggregateId = "a")).assertReused()
        log.versionOf("a").assert().isEqualTo(2)
        log.versionOf(b).assert().isEqualTo(1)
    }

    private fun CommandResult.assertReused() {
        status.assert().describedAs(toString()).isEqualTo(CommandResult.Status.REJECTED)
        error!!.code.assert().isEqualTo(FrameworkCodes.COMMAND_REQUEST_ID_REUSED)
    }

    @ParameterizedTest
    @MethodSource("logs")
    fun `a new request goes where its transformer sends it, or is refused as its transformer refuses it`(
        log: EventLog,
    ): Unit = runBlocking {
        val gateway = gateway(log)
        val b = beside("a", samePartition = false)
        gateway.opened("a")
        gateway.opened(b)
        finding = toEdit("a")
        succeeded(gateway.execute(request()))

        finding = toEdit(b)
        succeeded(gateway.execute(request("r-new"))).ref.id.assert().isEqualTo(b)
        finding = toEdit(null)
        gateway.execute(request("r-none")).error!!.code.assert().isEqualTo(FrameworkCodes.AGGREGATE_NOT_FOUND)
        finding = rejecting
        gateway.execute(request("r-rejected")).error!!.code.assert().isEqualTo("$CONTEXT.account.no-such-name")
    }

    @Test
    fun `a request without a request id is new, and looked up nowhere`(): Unit = runBlocking {
        val log = InMemoryEventLog(PARTITIONS)
        val reads = AdmissionReads(log)
        val gateway = gateway(log, reads)
        gateway.opened("a")
        finding = toEdit("a")
        succeeded(gateway.execute(request(requestId = null)))
        finding = toEdit(null)
        gateway.execute(request(requestId = null)).error!!.code.assert().isEqualTo(FrameworkCodes.AGGREGATE_NOT_FOUND)
        finding = rejecting
        gateway.execute(request(requestId = null)).error!!.code.assert().isEqualTo("$CONTEXT.account.no-such-name")
        reads.lookups.assert().isEmpty()
    }

    // What the answer is.

    @Test
    fun `a request that committed a rejection is answered with it, by whatever its transformer does now`(): Unit =
        runBlocking {
            val log = PartitionKeyedLog(PARTITIONS)
            val gateway = gateway(log)
            val b = beside("a", samePartition = false)
            gateway.opened("a")
            gateway.opened(b)
            finding = { CommandTarget(guard, Guard("savings"), "a", it.headers) }
            val first = gateway.execute(request())
            first.error!!.code.assert().isEqualTo("$CONTEXT.account.guarded")

            listOf(toEdit(b), toEdit(null), rejecting).forEach {
                finding = it
                val retried = gateway.execute(request())
                retried.status.assert().isEqualTo(CommandResult.Status.REJECTED)
                retried.error.assert().isEqualTo(first.error)
                retried.duplicate.assert().isTrue()
                retried.ref.assert().isEqualTo(first.ref)
                retried.version.assert().isEqualTo(first.version)
                retried.hop.stage.assert().isEqualTo(Stage.COMMITTED)
            }
            decided.assert().containsExactly("Guard")
        }

    @Test
    fun `a retry is found by the input's former name`(): Unit = runBlocking {
        val log = PartitionKeyedLog(PARTITIONS)
        val gateway = gateway(log)
        gateway.opened("a")
        finding = toEdit("a")
        val first = succeeded(gateway.execute(request()))
        // The command was renamed since: the stream names its input by the former name.
        val former = mapOf(CommandTransformer.TRANSFORMED_FROM to "$CONTEXT.account.$FORMER_PUT")
        val before = object : EventLog by log {
            override suspend fun findByRequestId(
                type: AggregateType,
                tenantId: String,
                requestId: String,
            ): RequestLookup? = (log.findByRequestId(type, tenantId, requestId) as? EventStreamRecord)
                ?.let { it.copyWith(headers = it.headers + former) }
        }
        val renamed = gateway(log, before)

        listOf(toEdit(beside("a", samePartition = false)), rejecting).forEach {
            finding = it
            renamed.execute(request()).assertDuplicateOf(first)
        }
        decided.assert().containsExactly("Edit")
    }

    @Test
    fun `a retry runs no validator, decides nothing and claims nothing`(): Unit = runBlocking {
        val log = PartitionKeyedLog(PARTITIONS)
        val reads = AdmissionReads(log)
        val validated = ArrayList<CommandCandidate>()
        val noting = CommandValidator {
            validated += it
            emptyList()
        }
        val gateway = gateway(log, reads, validators = listOf(noting))
        gateway.opened("a")
        finding = toEdit("a")
        val first = succeeded(gateway.execute(request()))
        validated.clear()

        finding = { CommandTarget(open, Open("again"), null, it.headers) }
        gateway.execute(request()).assertDuplicateOf(first)
        validated.assert().isEmpty()
        reads.claims.assert().isEmpty()
        decided.assert().containsExactly("Edit")
    }

    /** The projection `p` of the context, past every stream; `slow` is behind. */
    private val directory = object : SubscriptionDirectory {
        override fun kindOf(context: String, subscription: String): FunctionKind? =
            FunctionKind.PROJECT.takeIf { subscription == "p" || subscription == "slow" }

        override suspend fun hasHandled(subscription: String, stream: EventStreamRecord): Boolean = subscription == "p"
    }

    private fun handled(subscription: String) =
        WaitPlan.of(Hop.accepted(), Hop.committed(), Hop.handled(subscription)).within(1.minutes)

    @Test
    fun `a retry is answered at the hops its plan names that its commit has reached, streamed or not`(): Unit =
        runBlocking {
            val log = PartitionKeyedLog(PARTITIONS)
            val gateway = gateway(log, directory = directory)
            gateway.opened("a")
            finding = toEdit("a")
            val first = succeeded(gateway.execute(request()))

            finding = rejecting
            suspend fun stages(wait: WaitPlan) = gateway.send(request(wait = wait)).toList().onEach {
                it.transformedFrom.assert().isEqualTo(first.transformedFrom)
                it.ref.assert().isEqualTo(first.ref)
            }.map { it.hop.stage }
            stages(WaitPlan.of(Hop.accepted())).assert().containsExactly(Stage.ACCEPTED)
            stages(handled("p")).assert().containsExactly(Stage.ACCEPTED, Stage.COMMITTED, Stage.HANDLED)
            // Nothing signals a duplicate again: the wait stops at the last hop known, not at its timeout.
            stages(handled("slow")).assert().containsExactly(Stage.ACCEPTED, Stage.COMMITTED)
            gateway.execute(request(wait = handled("p"))).hop.assert().isEqualTo(Hop.handled("p", CONTEXT))
            gateway.execute(request(wait = handled("slow"))).assertDuplicateOf(first)
            var accepted = 0
            withContext(StreamedWait { accepted++ }) {
                gateway.send(request(wait = handled("p"))).toList().assert().hasSize(3)
            }
            accepted.assert().isEqualTo(1)
            // A plan it cannot follow is refused as any command's is.
            gateway.execute(request(wait = handled("none"))).error!!.code.assert()
                .isEqualTo(FrameworkCodes.WAIT_INVALID)
            decided.assert().containsExactly("Edit")
        }

    @Test
    fun `a service's call sent again is answered by its commit, and its wait is signalled as its first was`(): Unit =
        runBlocking {
            val log = PartitionKeyedLog(PARTITIONS)
            val gateway = gateway(log, directory = directory)
            gateway.opened("a")
            val waiting = WaitContext(
                "w-1",
                Origin("checkout", "node-9"),
                listOf(Hop.accepted(CONTEXT), Hop.committed(CONTEXT), Hop.handled("p", CONTEXT)),
                System.currentTimeMillis() + 1.minutes.inWholeMilliseconds,
            )
            val call = CallContext(
                commandId = "call-1",
                tenantId = TENANT,
                scope = Scope("alice", "home"),
                causation = Causation("root-1", "checkout/t/alice@1"),
                wait = waiting,
            )
            val service = Caller(subject = "service:checkout", service = true)
            val calling = request(caller = service).copyWith(call = call, wait = null)
            finding = toEdit("a")
            val first = succeeded(gateway.execute(calling))
            signals.clear()

            finding = rejecting
            val retried = gateway.execute(calling)

            retried.assertDuplicateOf(first)
            retried.commandId.assert().isEqualTo("call-1")
            signals.map { it.hop.stage }.assert().containsExactly(Stage.ACCEPTED, Stage.HANDLED, Stage.COMMITTED)
            signals.map { it.function.name }.first().assert().isEqualTo("Edit")
            decided.assert().containsExactly("Edit")
        }

    // What cannot be told.

    @Test
    fun `a request that cannot be looked up fails, never as refused or not found`(): Unit = runBlocking {
        val log = PartitionKeyedLog(PARTITIONS)
        val reads = AdmissionReads(log)
        val gateway = gateway(log, reads)
        gateway.opened("a")
        finding = toEdit("a")
        val first = succeeded(gateway.execute(request()))
        val broken = object : EventLog by log {
            override suspend fun findByRequestId(
                type: AggregateType,
                tenantId: String,
                requestId: String,
            ): RequestLookup? = error("corrupt record")
        }
        val undecidable = gateway(log, broken)

        listOf(toEdit(beside("a", samePartition = false)), toEdit(null), rejecting).forEach {
            finding = it
            reads.unavailable = true
            gateway.execute(request()).assertFailed(FrameworkCodes.STORAGE_UNAVAILABLE)
            reads.unavailable = false
            val unknown = undecidable.execute(request())
            unknown.assertFailed(FrameworkCodes.COMMAND_UNKNOWN)
            unknown.error!!.message.assert().doesNotContain("corrupt record")
            gateway.execute(request()).assertDuplicateOf(first)
        }
        decided.assert().containsExactly("Edit")
    }

    /** Whether the transformer moved an earlier attempt off the aggregate is not known: the retry does not run there. */
    @Test
    fun `a request left on the aggregate it names that cannot be looked up fails, and commits nothing there`(): Unit =
        runBlocking {
            val log = PartitionKeyedLog(PARTITIONS)
            val reads = AdmissionReads(log)
            val gateway = gateway(log, reads)
            val named = beside("a", samePartition = false)
            gateway.opened("a")
            gateway.opened(named)
            finding = toEdit("a")
            val first = succeeded(gateway.execute(request(aggregateId = named)))

            finding = toEdit(named)
            reads.unavailable = true
            gateway.execute(request(aggregateId = named)).assertFailed(FrameworkCodes.STORAGE_UNAVAILABLE)
            log.versionOf(named).assert().isEqualTo(1)
            reads.unavailable = false
            gateway.execute(request(aggregateId = named)).assertDuplicateOf(first)
            decided.assert().containsExactly("Edit")
        }

    /** The commit moved the aggregate to bob: who held it before is read from a history the kernel lost a part of. */
    @Test
    fun `a retry whose sender's right to its answer cannot be decided fails, never as refused or not found`(): Unit =
        runBlocking {
            val log = PartitionKeyedLog(PARTITIONS)
            val transfer = account.commandType(TransferOwner::class.java)
            finding = { CommandTarget(transfer, TransferOwner("bob"), "a", it.headers) }
            // Every aggregate takes a transfer, so a transformer names one where one type alone is served.
            gateway(log, models = listOf(account)).run {
                opened("a")
                succeeded(execute(request()))
            }
            val lost = object : EventLog by log {
                override fun read(ref: AggregateRef, fromVersion: Int, toVersion: Int): Flow<EventStreamRecord> =
                    emptyFlow()
            }
            val undecidable = gateway(log, kernel = Kernel(lost), models = listOf(account))
            listOf(toEdit(beside("a", samePartition = false)), toEdit(null), rejecting).forEach {
                finding = it
                undecidable.execute(request()).assertFailed(FrameworkCodes.COMMAND_UNKNOWN)
            }
        }

    /** The aggregate the retry goes to by now is not the request's: what is refused before it is, names the request's. */
    @Test
    fun `a retry refused by its lookup names the function and the aggregate it asked for, not the one it became`():
        Unit = runBlocking {
        val log = PartitionKeyedLog(PARTITIONS)
        val reads = AdmissionReads(log)
        val gateway = gateway(log, reads)
        val broken = object : EventLog by log {
            override suspend fun findByRequestId(
                type: AggregateType,
                tenantId: String,
                requestId: String,
            ): RequestLookup? = error("corrupt record")
        }
        finding = { CommandTarget(post, Post("savings"), "l-1", it.headers) }
        fun CommandResult.assertRefusedAsAsked(code: String) {
            error!!.code.assert().isEqualTo(code)
            ref.type.assert().isEqualTo(account.type)
            function.assert().isEqualTo(FunctionInfo(FunctionKind.COMMAND, CONTEXT, "account", "Put"))
        }

        reads.unavailable = true
        gateway.execute(request()).assertRefusedAsAsked(FrameworkCodes.STORAGE_UNAVAILABLE)
        reads.unavailable = false
        gateway(log, broken).execute(request()).assertRefusedAsAsked(FrameworkCodes.COMMAND_UNKNOWN)
        log.voidRequest(ledger.type.ref(TENANT, "l-1"), USED, null)
        gateway.execute(request()).assertRefusedAsAsked(FrameworkCodes.COMMAND_REQUEST_VOIDED)
        decided.assert().isEmpty()
    }

    private fun CommandResult.assertFailed(code: String) {
        status.assert().describedAs(toString()).isEqualTo(CommandResult.Status.FAILED)
        error!!.code.assert().isEqualTo(code)
        error!!.violations.assert().isEmpty()
    }

    @Test
    fun `a request that was voided is refused for good, by whatever its transformer does now`(): Unit = runBlocking {
        val log = PartitionKeyedLog(PARTITIONS)
        val gateway = gateway(log)
        val b = beside("a", samePartition = false)
        gateway.opened("a")
        gateway.opened(b)
        log.voidRequest(ref("a"), USED, null)

        listOf(toEdit("a"), toEdit(b), toEdit(null), rejecting).forEach {
            finding = it
            val refused = gateway.execute(request())
            refused.status.assert().isEqualTo(CommandResult.Status.REJECTED)
            refused.error!!.code.assert().isEqualTo(FrameworkCodes.COMMAND_REQUEST_VOIDED)
        }
        decided.assert().isEmpty()
    }

    /** The call of a saga that handles the commit [source], under a request id it derived, its command's id too. */
    private fun sourced(id: String, source: String?): ServerCommandRequest {
        val (scope, causation) = Scope("alice", "home") to Causation("root-1", "checkout/t/alice@1")
        return request(id, caller = Caller(subject = "service:checkout", service = true))
            .copyWith(call = CallContext(id, TENANT, scope, causation, sourceAppendId = source), wait = null)
    }

    private suspend fun CommandGateway.assertConflict(id: String, held: String?) {
        assertThrows<SourceCommitConflictException> { execute(sourced(id, SENT)) }
            .run { listOf(requestId, sent, stored) }.assert().describedAs(id).isEqualTo(listOf(id, SENT, held))
    }

    @ParameterizedTest
    @MethodSource("logs")
    fun `a call whose request another source committed or voided conflicts, by whatever its transformer does now`(
        log: EventLog,
    ): Unit = runBlocking {
        val gateway = gateway(log)
        gateway.opened("a")
        finding = toEdit("a")
        val first = succeeded(gateway.execute(sourced("wow:made", STORED)))
        log.voidRequest(ref("a"), "wow:void", STORED)
        log.voidRequest(ref("a"), "wow:void-unnamed", null)

        listOf(toEdit("a"), toEdit(null), rejecting).forEach {
            finding = it
            gateway.assertConflict("wow:made", STORED)
            gateway.assertConflict("wow:void", STORED)
            gateway.assertConflict("wow:void-unnamed", null)
            gateway.execute(sourced("wow:made", STORED)).assertDuplicateOf(first)
            listOf(sourced("wow:void", STORED), sourced("wow:void-unnamed", null)).forEach { same ->
                gateway.execute(same).error!!.code.assert().isEqualTo(FrameworkCodes.COMMAND_REQUEST_VOIDED)
            }
        }
        decided.assert().containsExactly("Edit")
    }

    @Test
    fun `a conflict with the void of one type is not hidden by the lookup of a later type that fails`(): Unit =
        runBlocking {
            val log = InMemoryEventLog(PARTITIONS)
            log.voidRequest(ref("a"), "wow:void", STORED)
            val broken = object : EventLog by log {
                override suspend fun findByRequestId(
                    type: AggregateType,
                    tenantId: String,
                    requestId: String,
                ): RequestLookup? =
                    if (type == ledger.type) error("corrupt record") else log.findByRequestId(type, tenantId, requestId)
            }
            finding = rejecting
            gateway(log, broken).assertConflict("wow:void", STORED)
        }

    // An attempt still in flight: no lookup sees it, and the request key meets it where it spans both aggregates.

    private suspend fun racing(log: EventLog, samePartition: Boolean): Pair<CommandResult, CommandResult> =
        coroutineScope {
            val gateway = gateway(log)
            val b = beside("a", samePartition)
            gateway.opened("a")
            gateway.opened(b)
            val release = CompletableDeferred<Unit>()
            hold = release
            finding = toEdit("a")
            val first = async { gateway.execute(request()) }
            editing.await()
            // The retry decides at once, commits first, and the first attempt's append meets it.
            hold = null
            finding = toEdit(b)
            val retried = gateway.execute(request())
            release.complete(Unit)
            first.await() to retried
        }

    @ParameterizedTest
    @MethodSource("logs")
    fun `two attempts at once on two aggregates of a partition commit once, and both are answered by it`(
        log: EventLog,
    ): Unit = runBlocking {
        val (first, retried) = racing(log, samePartition = true)
        succeeded(retried)
        first.assertDuplicateOf(retried)
        log.versionOf("a").assert().isEqualTo(1)
    }

    @Test
    fun `two attempts at once on two aggregates of two partitions commit once where the key spans the type`(): Unit =
        runBlocking {
            val log = InMemoryEventLog(PARTITIONS)
            val (first, retried) = racing(log, samePartition = false)
            succeeded(retried)
            first.assertDuplicateOf(retried)
            log.versionOf("a").assert().isEqualTo(1)
        }

    /** The limit [CommandTransformer] states: MongoDB's key does not meet an attempt still in flight elsewhere. */
    @Test
    fun `two attempts at once on two aggregates of two partitions both commit where the key is a partition's`(): Unit =
        runBlocking {
            val log = PartitionKeyedLog(PARTITIONS)
            val (first, retried) = racing(log, samePartition = false)
            succeeded(retried)
            succeeded(first)
            first.ref.assert().isNotEqualTo(retried.ref)
        }

    /**
     * The other limit [CommandTransformer] states: only the type the transformer sends the retry to is looked up, and a
     * request key spans one type, so a commit on another type is not seen, on either log and in either direction.
     */
    @ParameterizedTest
    @MethodSource("logs")
    fun `a retry its transformer sends to an aggregate of another type commits a second time`(log: EventLog): Unit =
        runBlocking {
            val gateway = gateway(log)
            gateway.opened("a")
            val toPost: (CommandInput) -> CommandTarget = { CommandTarget(post, Post("savings"), "l-1", it.headers) }
            listOf(toEdit("a") to toPost, toPost to toEdit("a")).forEachIndexed { index, (before, now) ->
                finding = before
                val first = succeeded(gateway.execute(request("r-$index")))
                finding = now
                succeeded(gateway.execute(request("r-$index"))).ref.type.assert().isNotEqualTo(first.ref.type)
            }
            decided.assert().containsExactly("Edit", "Post", "Post", "Edit")
        }

    private companion object {
        const val SENT = "019a00d8-cc18-7c5e-9b3a-4f1d2e6a8c07"
        const val STORED = "019a00d8-ce80-7c5e-9b3a-4f1d2e6a8c07"
    }
}
