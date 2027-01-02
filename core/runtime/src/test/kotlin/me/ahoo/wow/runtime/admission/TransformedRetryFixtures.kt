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
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.toList
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateRef
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.aggregate.Creation
import me.ahoo.wow.api.aggregate.Scope
import me.ahoo.wow.api.caller.Caller
import me.ahoo.wow.api.decide.Decision
import me.ahoo.wow.api.decide.RejectedException
import me.ahoo.wow.api.decide.Rejection
import me.ahoo.wow.api.result.CommandResult
import me.ahoo.wow.api.result.WaitPlan
import me.ahoo.wow.kernel.AggregateModel
import me.ahoo.wow.kernel.CommandType
import me.ahoo.wow.kernel.CommandTypes
import me.ahoo.wow.kernel.Kernel
import me.ahoo.wow.kernel.WritePolicies
import me.ahoo.wow.kernel.aggregate
import me.ahoo.wow.kernel.memory.InMemoryEventLog
import me.ahoo.wow.runtime.Executor
import me.ahoo.wow.runtime.wait.LocalSignalSender
import me.ahoo.wow.runtime.wait.SignalSender
import me.ahoo.wow.runtime.wait.SubscriptionDirectory
import me.ahoo.wow.runtime.wait.WaitCoordinator
import me.ahoo.wow.runtime.wait.WaitOptions
import me.ahoo.wow.runtime.wait.WaitRegistry
import me.ahoo.wow.spi.log.AggregateTail
import me.ahoo.wow.spi.log.Append
import me.ahoo.wow.spi.log.AppendOutcome
import me.ahoo.wow.spi.log.CreationClaim
import me.ahoo.wow.spi.log.EventLog
import me.ahoo.wow.spi.log.EventStreamRecord
import me.ahoo.wow.spi.log.KeyChanges
import me.ahoo.wow.spi.log.LogEntry
import me.ahoo.wow.spi.log.LogPosition
import me.ahoo.wow.spi.log.Partitioner
import me.ahoo.wow.spi.log.RequestLookup
import me.ahoo.wow.spi.tenant.TenantPolicy
import me.ahoo.wow.spi.wait.Origin
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.time.Duration.Companion.seconds

/**
 * A log whose request key leads with the partition, as MongoDB's does: each partition's streams are in a log of their
 * own, so a request id used in one partition is not met by an append in another. It keeps the creations' claims, as
 * MongoDB's must.
 */
internal class PartitionKeyedLog(
    override val partitions: Int,
    private val logs: List<InMemoryEventLog> = List(partitions) { InMemoryEventLog(partitions) },
) : EventLog by logs.first() {
    private val claims = ConcurrentHashMap<Triple<AggregateType, String, String>, CreationClaim>()

    private fun of(ref: AggregateRef): InMemoryEventLog = logs[Partitioner.partitionOf(ref, partitions)]

    override suspend fun append(stream: EventStreamRecord, transport: ByteArray?): AppendOutcome =
        of(stream.ref).append(stream, transport)

    override suspend fun appendAll(streams: List<Append>): List<AppendOutcome> =
        of(streams.first().stream.ref).appendAll(streams)

    override fun read(ref: AggregateRef, fromVersion: Int, toVersion: Int): Flow<EventStreamRecord> =
        of(ref).read(ref, fromVersion, toVersion)

    override suspend fun readKeyChanges(ref: AggregateRef, fromVersion: Int): List<KeyChanges> =
        of(ref).readKeyChanges(ref, fromVersion)

    override suspend fun readTail(ref: AggregateRef, fromVersion: Int, earlier: Int): AggregateTail =
        of(ref).readTail(ref, fromVersion, earlier)

    override fun readEntries(ref: AggregateRef, fromVersion: Int, toVersion: Int): Flow<LogEntry> =
        of(ref).readEntries(ref, fromVersion, toVersion)

    override suspend fun positionOf(ref: AggregateRef, version: Int): LogPosition? = of(ref).positionOf(ref, version)

    override suspend fun findByRequestId(ref: AggregateRef, requestId: String): RequestLookup? =
        of(ref).findByRequestId(ref, requestId)

    /** A stream before a void, as MongoDB's read across the partitions answers. */
    override suspend fun findByRequestId(type: AggregateType, tenantId: String, requestId: String): RequestLookup? =
        logs.mapNotNull { it.findByRequestId(type, tenantId, requestId) }
            .maxByOrNull { (it as? EventStreamRecord)?.version ?: 0 }

    override suspend fun voidRequest(ref: AggregateRef, requestId: String, sourceAppendId: String?): RequestLookup =
        of(ref).voidRequest(ref, requestId, sourceAppendId)

    /** Written out, not delegated: one partition's log alone would say that its key spans the type. */
    override fun sharesRequestKey(one: AggregateRef, other: AggregateRef): Boolean =
        one.type == other.type && one.tenantId == other.tenantId &&
            Partitioner.partitionOf(one, partitions) == Partitioner.partitionOf(other, partitions)

    override suspend fun claimCreation(
        type: AggregateType,
        tenantId: String,
        requestId: String,
        claim: CreationClaim,
    ): CreationClaim = claims.putIfAbsent(Triple(type, tenantId, requestId), claim) ?: claim

    override suspend fun hasCreationClaims(type: AggregateType): Boolean =
        claims.keys.any { it.first == type }

    override suspend fun head(partition: Int): Long? = logs[partition].head(partition)
}

/**
 * An account a request names by its name alone, a ledger beside it, and a transformer whose answer the test changes
 * between two attempts of a request, as data the first attempt changed does (#10876).
 */
abstract class TransformedRetryFixtures {
    data class Open(val name: String)
    data class Edit(val name: String)
    data class Guard(val name: String)
    data class Post(val name: String)

    /** Mounted: a request sends it with a name, and no aggregate decides it. */
    data class Put(val name: String)

    /** Mounted, as [Put]: another command of the same shape. */
    data class Drop(val name: String)
    data class Opened(val name: String)
    data class Edited(val name: String)
    data class Guarded(val name: String)
    data class Posted(val name: String)

    class Account {
        var name = ""
    }

    class Ledger

    /** The commands decided, by the class of their body, in order. */
    protected val decided = CopyOnWriteArrayList<String>()

    /** While not null, deciding [Edit] waits for it. */
    @Volatile
    protected var hold: CompletableDeferred<Unit>? = null

    /** Completed once an [Edit] is being decided. */
    protected val editing = CompletableDeferred<Unit>()

    protected val account: AggregateModel<Account> = aggregate(CONTEXT, "account") {
        initial { Account() }
        decide<Open>(Creation.REQUIRED) { _, body ->
            decided += "Open"
            Decision.events(Opened(body.name))
        }
        decideSuspending<Edit> { _, body ->
            decided += "Edit"
            val waiting = hold
            editing.complete(Unit)
            waiting?.await()
            Decision.events(Edited(body.name))
        }
        // A rejection its events record: its request committed, and its retry is answered with it.
        decide<Guard> { _, body ->
            decided += "Guard"
            Decision.reject("guarded", "${body.name} is guarded.", listOf(Guarded(body.name)))
        }
        mount<Put>()
        alias<Put>(FORMER_PUT)
        mount<Drop>()
        evolve<Opened> { name = it.name }
        evolve<Edited> { name = it.name }
        evolve<Guarded> { }
    }

    protected val ledger: AggregateModel<Ledger> = aggregate(CONTEXT, "ledger") {
        initial { Ledger() }
        decide<Post>(Creation.ALLOWED) { _, body ->
            decided += "Post"
            Decision.events(Posted(body.name))
        }
        evolve<Posted> { }
    }

    protected val put: CommandType = account.findMountedCommandType("$CONTEXT.account.Put")!!
    protected val drop: CommandType = account.findMountedCommandType("$CONTEXT.account.Drop")!!
    protected val open: CommandType = account.commandType(Open::class.java)
    protected val edit: CommandType = account.commandType(Edit::class.java)
    protected val guard: CommandType = account.commandType(Guard::class.java)
    protected val post: CommandType = ledger.commandType(Post::class.java)

    /** What the transformer of [Put] and [Drop] makes of a request now. */
    @Volatile
    protected var finding: (CommandInput) -> CommandTarget = { error("The test says what the transformer finds.") }

    protected fun toEdit(id: String?): (CommandInput) -> CommandTarget =
        { CommandTarget(edit, Edit("edited"), id, it.headers) }

    protected val rejecting: (CommandInput) -> CommandTarget =
        { throw RejectedException(Rejection("no-such-name", "No account is named so.")) }

    private fun transformer(input: CommandType) = object : CommandTransformer {
        override val input = input

        override suspend fun transform(input: CommandInput): CommandTarget = finding(input)
    }

    protected val signals = CopyOnWriteArrayList<CommandResult>()

    /** The gateway over [log], its admission reading it through [reads]. */
    protected fun gateway(
        log: EventLog,
        reads: EventLog = log,
        authorizer: CommandAuthorizer = CommandAuthorizer.ALLOW_ALL,
        validators: List<CommandValidator> = emptyList(),
        policies: WritePolicies = WritePolicies.NONE,
        tenants: TenantPolicy = TenantPolicy.CALLERS,
        directory: SubscriptionDirectory = SubscriptionDirectory.NONE,
        inputs: List<CommandType> = listOf(put, drop),
        models: List<AggregateModel<*>> = listOf(ledger, account),
        kernel: Kernel = Kernel(log, policies = policies, commandTypes = CommandTypes.of(models)),
    ): CommandGateway {
        val origin = Origin(CONTEXT, "node-1")
        val waits = WaitRegistry()
        val coordinator = WaitCoordinator(
            Executor(kernel),
            waits,
            directory,
            LocalSignalSender(origin.node, waits, remote = SignalSender { _, signal, _ -> signals += signal.result }),
            origin,
            WaitOptions(maxTimeout = 30.seconds),
        )
        return CommandGateway(
            ModelRegistry(models),
            mapOf(CONTEXT to coordinator),
            authorizer = authorizer,
            transformers = inputs.map(::transformer),
            validators = validators,
            tenants = tenants,
            committed = CommittedRequests.of(reads),
            policies = policies,
        )
    }

    protected val alice = Caller(TENANT, Scope("alice", "home"), subject = "alice")
    protected val bob = Caller(TENANT, Scope("bob", "home"), subject = "bob")

    protected fun request(
        requestId: String? = USED,
        command: String = "Put",
        aggregateId: String? = null,
        caller: Caller = alice,
        wait: WaitPlan = WaitPlan.COMMITTED,
        body: String = """{"name":"savings"}""",
    ) = ServerCommandRequest(
        context = CONTEXT,
        aggregate = "account",
        command = command,
        body = CommandBody.of(body),
        caller = caller,
        aggregateId = aggregateId,
        requestId = requestId,
        wait = wait,
    )

    /** An account of alice's under [id], opened by a request of its own. */
    protected suspend fun CommandGateway.opened(id: String, caller: Caller = alice) {
        val opening = request("open-$id", "Open", id, caller)
        execute(opening).status.assert().isEqualTo(CommandResult.Status.SUCCEEDED)
        decided.clear()
    }

    /** An account id whose partition is, or is not, [of]'s. */
    protected fun beside(of: String, samePartition: Boolean): String =
        generateSequence(1) { it + 1 }.map { "beside-$it" }
            .first { (partitionOf(it) == partitionOf(of)) == samePartition }

    private fun partitionOf(id: String) = Partitioner.partitionOf(ref(id), PARTITIONS)

    protected fun ref(id: String): AggregateRef = account.type.ref(TENANT, id)

    protected suspend fun EventLog.versionOf(id: String): Int = read(ref(id)).toList().size

    protected fun CommandResult.assertDuplicateOf(first: CommandResult) {
        status.assert().describedAs(toString()).isEqualTo(CommandResult.Status.SUCCEEDED)
        duplicate.assert().isTrue()
        ref.assert().isEqualTo(first.ref)
        version.assert().isEqualTo(first.version)
        transformedFrom.assert().isEqualTo(first.transformedFrom)
    }

    protected fun succeeded(result: CommandResult): CommandResult = result.also {
        it.status.assert().describedAs(it.toString()).isEqualTo(CommandResult.Status.SUCCEEDED)
        it.duplicate.assert().isFalse()
    }

    protected companion object {
        const val CONTEXT = "bank"
        const val TENANT = "acme"
        const val PARTITIONS = 4
        const val USED = "r-used"

        /** The name [Put] had before. */
        const val FORMER_PUT = "Store"

        /** Both request keys: the type's, as PostgreSQL's, and a partition's, as MongoDB's. */
        @JvmStatic
        fun logs(): List<EventLog> = listOf(InMemoryEventLog(PARTITIONS), PartitionKeyedLog(PARTITIONS))
    }
}
