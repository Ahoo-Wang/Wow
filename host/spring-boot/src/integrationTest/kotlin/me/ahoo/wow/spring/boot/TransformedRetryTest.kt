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

package me.ahoo.wow.spring.boot

import com.mongodb.client.MongoClient
import com.mongodb.client.MongoClients
import com.zaxxer.hikari.HikariConfig
import com.zaxxer.hikari.HikariDataSource
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateRef
import me.ahoo.wow.api.aggregate.Creation
import me.ahoo.wow.api.aggregate.Scope
import me.ahoo.wow.api.caller.Caller
import me.ahoo.wow.api.decide.Decision
import me.ahoo.wow.api.decide.RejectedException
import me.ahoo.wow.api.decide.Rejection
import me.ahoo.wow.api.result.CommandResult
import me.ahoo.wow.api.result.FrameworkCodes
import me.ahoo.wow.kernel.CommandType
import me.ahoo.wow.kernel.Kernel
import me.ahoo.wow.kernel.WritePolicies
import me.ahoo.wow.kernel.aggregate
import me.ahoo.wow.mongo.log.MongoEventLog
import me.ahoo.wow.runtime.Executor
import me.ahoo.wow.runtime.admission.CommandAction
import me.ahoo.wow.runtime.admission.CommandBody
import me.ahoo.wow.runtime.admission.CommandGateway
import me.ahoo.wow.runtime.admission.CommandInput
import me.ahoo.wow.runtime.admission.CommandTarget
import me.ahoo.wow.runtime.admission.CommandTransformer
import me.ahoo.wow.runtime.admission.CommittedRequests
import me.ahoo.wow.runtime.admission.ModelRegistry
import me.ahoo.wow.runtime.admission.ServerCommandRequest
import me.ahoo.wow.runtime.wait.LocalSignalSender
import me.ahoo.wow.runtime.wait.SubscriptionDirectory
import me.ahoo.wow.runtime.wait.WaitCoordinator
import me.ahoo.wow.runtime.wait.WaitOptions
import me.ahoo.wow.runtime.wait.WaitRegistry
import me.ahoo.wow.spi.auth.Authorization
import me.ahoo.wow.spi.log.EventLog
import me.ahoo.wow.spi.log.Partitioner
import me.ahoo.wow.spi.store.Store
import me.ahoo.wow.spi.store.StoreConfig
import me.ahoo.wow.spi.store.StoreProvider
import me.ahoo.wow.spi.store.StoreResources
import me.ahoo.wow.spi.wait.Origin
import me.ahoo.wow.tck.containers.WowContainers
import org.junit.jupiter.api.Test
import java.util.ServiceLoader
import java.util.UUID
import kotlin.time.Duration.Companion.seconds

/**
 * A request whose [CommandTransformer] makes something else of it when it is sent again, on a real store (#10876): the
 * account it finds by name is another one, in the partition of the first or in another, or the one the request names,
 * which it moved the first off, or there is none, or it rejects the request, or it now edits what it created. The request is answered by its commit and commits nothing more, whether
 * the store's request key spans the type (PostgreSQL) or a partition (MongoDB). A type nothing was written to is asked
 * for the request too, once the transformer rejects it: that a store holds nothing of it yet is no failure.
 */
abstract class TransformedRetrySpec {
    data class Open(val name: String)
    data class Edit(val name: String)

    /** Mounted: a request sends it with a name, and no aggregate decides it. */
    data class Put(val name: String)
    data class Opened(val name: String)
    data class Edited(val name: String)
    data class Post(val name: String)
    data class Posted(val name: String)

    class Account

    class Ledger

    private val context = "transformed_" + UUID.randomUUID().toString().replace("-", "").take(CONTEXT_SUFFIX)

    /** While not null, deciding [Edit] waits for it. */
    @Volatile
    private var hold: CompletableDeferred<Unit>? = null
    private val editing = CompletableDeferred<Unit>()

    private val account = aggregate<Account>(context, "account") {
        initial { Account() }
        decide<Open>(Creation.REQUIRED) { _, body -> Decision.events(Opened(body.name)) }
        decideSuspending<Edit> { _, body ->
            val waiting = hold
            editing.complete(Unit)
            waiting?.await()
            Decision.events(Edited(body.name))
        }
        mount<Put>()
        evolve<Opened> { }
        evolve<Edited> { }
    }

    /** Served beside the accounts, and never written to. */
    private val ledger = aggregate<Ledger>(context, "ledger") {
        initial { Ledger() }
        decide<Post>(Creation.ALLOWED) { _, body -> Decision.events(Posted(body.name)) }
        evolve<Posted> { }
    }

    /** What the transformer of [Put] makes of a request now. */
    @Volatile
    private var finding: (CommandInput) -> CommandTarget = { error("The test says what the transformer finds.") }

    private val transformer = object : CommandTransformer {
        override val input: CommandType = checkNotNull(account.findMountedCommandType("$context.account.Put"))

        override suspend fun transform(input: CommandInput): CommandTarget = finding(input)
    }

    /** The log of [context] on this backend, its schema created, with [PARTITIONS] partitions. */
    protected abstract fun log(context: String): EventLog

    protected val log: EventLog by lazy { log(context) }

    /** What the authorizer answers a command. */
    @Volatile
    private var rule: (CommandAction) -> Authorization = { Authorization.Allowed }

    private val gateway by lazy {
        val origin = Origin(context, "node-1")
        val registry = WaitRegistry()
        val coordinator = WaitCoordinator(
            Executor(Kernel(log), laneCapacity = 4),
            registry,
            SubscriptionDirectory.NONE,
            LocalSignalSender(origin.node, registry),
            origin,
            WaitOptions(maxTimeout = 30.seconds),
        )
        CommandGateway(
            ModelRegistry(listOf(ledger, account)),
            mapOf(context to coordinator),
            authorizer = { _, action -> rule(action) },
            transformers = listOf(transformer),
            committed = CommittedRequests.of(log),
            policies = WritePolicies.NONE,
        )
    }

    private val alice = Caller(TENANT, Scope("alice"), subject = "alice")
    private val bob = Caller(TENANT, Scope("bob"), subject = "bob")

    private fun request(
        requestId: String = REQUEST,
        command: String = "Put",
        aggregateId: String? = null,
        caller: Caller = alice,
    ) = ServerCommandRequest(
        context = context,
        aggregate = "account",
        command = command,
        body = CommandBody.of("""{"name":"savings"}"""),
        caller = caller,
        aggregateId = aggregateId,
        requestId = requestId,
    )

    private fun ref(id: String): AggregateRef = account.type.ref(TENANT, id)

    private fun beside(samePartition: Boolean): String = generateSequence(1) { it + 1 }.map { "beside-$it" }.first {
        val partition = Partitioner.partitionOf(ref(it), PARTITIONS)
        (partition == Partitioner.partitionOf(ref("a"), PARTITIONS)) == samePartition
    }

    protected suspend fun versionOf(id: String): Int = log.read(ref(id)).toList().size

    private fun toEdit(id: String?): (CommandInput) -> CommandTarget =
        { CommandTarget(account.commandType(Edit::class.java), Edit("edited"), id, it.headers) }

    private val toOpen: (CommandInput) -> CommandTarget =
        { CommandTarget(account.commandType(Open::class.java), Open((it.body as Put).name), null, it.headers) }

    private val rejecting: (CommandInput) -> CommandTarget =
        { throw RejectedException(Rejection("no-such-name", "No account is named so.")) }

    private suspend fun opened(vararg ids: String) = ids.forEach {
        succeeded(gateway.execute(request("open-$it", "Open", it)))
    }

    private fun succeeded(result: CommandResult): CommandResult = result.also {
        it.status.assert().describedAs(it.toString()).isEqualTo(CommandResult.Status.SUCCEEDED)
        it.duplicate.assert().describedAs(it.toString()).isFalse()
    }

    private fun CommandResult.assertDuplicateOf(first: CommandResult) {
        status.assert().describedAs(toString()).isEqualTo(CommandResult.Status.SUCCEEDED)
        duplicate.assert().describedAs(toString()).isTrue()
        ref.assert().isEqualTo(first.ref)
        version.assert().isEqualTo(first.version)
        transformedFrom.assert().isEqualTo(first.transformedFrom)
    }

    private fun assertMoved(samePartition: Boolean, naming: Boolean = false): Unit = runBlocking {
        val other = beside(samePartition)
        val named = other.takeIf { naming }
        opened("a", other)
        finding = toEdit("a")
        val first = succeeded(gateway.execute(request(aggregateId = named)))

        finding = toEdit(other)
        gateway.execute(request(aggregateId = named)).assertDuplicateOf(first)

        versionOf("a").assert().isEqualTo(2)
        versionOf(other).assert().isEqualTo(1)
    }

    @Test
    fun `a retry its transformer finds another aggregate for in the partition is answered by its commit`() =
        assertMoved(samePartition = true)

    @Test
    fun `a retry its transformer finds another aggregate for in another partition is answered by its commit`() =
        assertMoved(samePartition = false)

    @Test
    fun `a retry left on the aggregate it names is answered by the commit in another partition it was moved to`() =
        assertMoved(samePartition = false, naming = true)

    @Test
    fun `a retry its transformer finds the aggregate for that it created is answered by its creation`(): Unit =
        runBlocking {
            finding = toOpen
            val first = succeeded(gateway.execute(request()))

            finding = toEdit(first.ref.id)
            gateway.execute(request()).assertDuplicateOf(first)

            versionOf(first.ref.id).assert().isEqualTo(1)
        }

    /** That admission gave the id is on the stream the store gives back, so the retry is authorized as its first was. */
    @Test
    fun `a retry of a creation is authorized without the id admission gave it, now an edit of it or rejected`(): Unit =
        runBlocking {
            rule = { action ->
                val named = action.creation != Creation.NONE && action.ref.id != CommandGateway.UNADDRESSED
                if (named) Authorization.Denied("The service names its accounts.") else Authorization.Allowed
            }
            finding = toOpen
            val first = succeeded(gateway.execute(request()))

            listOf(toEdit(first.ref.id), rejecting).forEach {
                finding = it
                gateway.execute(request()).assertDuplicateOf(first)
            }
            versionOf(first.ref.id).assert().isEqualTo(1)
        }

    @Test
    fun `a retry its transformer finds nothing for, or rejects, is answered by its commit`(): Unit = runBlocking {
        opened("a")
        finding = toEdit("a")
        val first = succeeded(gateway.execute(request()))

        listOf(toEdit(null), rejecting).forEach {
            finding = it
            gateway.execute(request()).assertDuplicateOf(first)
        }
        versionOf("a").assert().isEqualTo(2)
    }

    @Test
    fun `a request of its own commits, and a stranger is told of a used one what it is told of an unused one`(): Unit =
        runBlocking {
            val other = beside(samePartition = false)
            opened("a", other)
            finding = toEdit("a")
            succeeded(gateway.execute(request()))

            finding = rejecting
            val used = gateway.execute(request(caller = bob))
            val unused = gateway.execute(request("put-unused", caller = bob))
            used.status.assert().isEqualTo(CommandResult.Status.REJECTED)
            used.error.assert().isEqualTo(unused.error)
            used.ref.assert().isEqualTo(unused.ref)
            used.hop.assert().isEqualTo(unused.hop)

            finding = toEdit(other)
            val withheld = gateway.execute(request(caller = bob))
            withheld.error!!.code.assert().isEqualTo(FrameworkCodes.AGGREGATE_NOT_FOUND)
            withheld.ref.id.assert().isEqualTo(other)
            versionOf(other).assert().isEqualTo(1)
            succeeded(gateway.execute(request("put-2"))).ref.id.assert().isEqualTo(other)
        }

    /** What this backend holds once [first] and [second], two attempts at once on two partitions, both ended. */
    protected abstract suspend fun assertAtOnce(first: CommandResult, second: CommandResult)

    @Test
    fun `two attempts at once that were given aggregates of two partitions`(): Unit = runBlocking {
        val other = beside(samePartition = false)
        opened("a", other)
        val release = CompletableDeferred<Unit>()
        hold = release
        finding = toEdit("a")
        val first = async { gateway.execute(request()) }
        withTimeout(TIMEOUT) { editing.await() }
        hold = null
        finding = toEdit(other)
        val second = withTimeout(TIMEOUT) { gateway.execute(request()) }
        succeeded(second).ref.id.assert().isEqualTo(other)
        release.complete(Unit)
        assertAtOnce(withTimeout(TIMEOUT) { first.await() }, second)
    }

    protected companion object {
        const val TENANT = "acme"
        const val REQUEST = "put-1"
        const val PARTITIONS = 4
        const val CONTEXT_SUFFIX = 12
        val TIMEOUT = 20.seconds
    }
}

/** [TransformedRetrySpec] on MongoDB, whose request key is unique per partition. */
class MongoTransformedRetryTest : TransformedRetrySpec() {
    /**
     * The limit [me.ahoo.wow.runtime.admission.CommandTransformer] states: neither attempt sees the other, and no key
     * meets the two, so both commit.
     */
    override suspend fun assertAtOnce(first: CommandResult, second: CommandResult) {
        first.status.assert().describedAs(first.toString()).isEqualTo(CommandResult.Status.SUCCEEDED)
        first.duplicate.assert().isFalse()
        first.ref.id.assert().isEqualTo("a")
        versionOf("a").assert().isEqualTo(2)
        versionOf(second.ref.id).assert().isEqualTo(2)
    }

    override fun log(context: String): EventLog =
        MongoEventLog(client, "wow_transformed_retry", context, PARTITIONS).also { it.createSchema() }

    private companion object {
        val client: MongoClient by lazy { MongoClients.create(WowContainers.mongoUrl) }
    }
}

/** [TransformedRetrySpec] on PostgreSQL, whose request key is unique per type and tenant. */
class PostgresTransformedRetryTest : TransformedRetrySpec() {
    /** The first attempt's append meets the second's commit at the request key, and is its duplicate. */
    override suspend fun assertAtOnce(first: CommandResult, second: CommandResult) {
        first.status.assert().describedAs(first.toString()).isEqualTo(CommandResult.Status.SUCCEEDED)
        first.duplicate.assert().isTrue()
        first.ref.assert().isEqualTo(second.ref)
        versionOf("a").assert().isEqualTo(1)
        versionOf(second.ref.id).assert().isEqualTo(2)
    }

    override fun log(context: String): EventLog = store.log(context, PARTITIONS).also { store.createSchemas() }

    private companion object {
        val store: Store by lazy {
            val postgres = WowContainers.postgres
            val dataSource = HikariDataSource(
                HikariConfig().apply {
                    jdbcUrl = postgres.jdbcUrl
                    username = postgres.username
                    password = postgres.password
                    maximumPoolSize = 4
                },
            )
            ServiceLoader.load(StoreProvider::class.java).first { it.type == "postgres" }
                .open(StoreConfig.of("main", "postgres", resources = StoreResources.of(mapOf("data" to dataSource))))
        }
    }
}
