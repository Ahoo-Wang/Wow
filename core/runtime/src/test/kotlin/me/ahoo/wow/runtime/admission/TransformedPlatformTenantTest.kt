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

import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.access.accessPolicy
import me.ahoo.wow.api.aggregate.Creation
import me.ahoo.wow.api.aggregate.Ownership
import me.ahoo.wow.api.aggregate.Scope
import me.ahoo.wow.api.caller.Caller
import me.ahoo.wow.api.caller.Operator
import me.ahoo.wow.api.caller.TargetScope
import me.ahoo.wow.api.client.CommandRejectedException
import me.ahoo.wow.api.client.CommandRequest
import me.ahoo.wow.api.decide.Causation
import me.ahoo.wow.api.decide.Command
import me.ahoo.wow.api.decide.Decision
import me.ahoo.wow.api.result.CommandResult
import me.ahoo.wow.api.result.FrameworkCodes
import me.ahoo.wow.api.result.TransformedFrom
import me.ahoo.wow.api.result.WaitPlan
import me.ahoo.wow.kernel.AggregateModel
import me.ahoo.wow.kernel.CommandType
import me.ahoo.wow.kernel.Kernel
import me.ahoo.wow.kernel.WritePolicies
import me.ahoo.wow.kernel.aggregate
import me.ahoo.wow.kernel.memory.InMemoryEventLog
import me.ahoo.wow.kernel.memory.InMemoryTopics
import me.ahoo.wow.runtime.Executor
import me.ahoo.wow.runtime.client.InProcessCommandClient
import me.ahoo.wow.runtime.cluster.TopicRouter
import me.ahoo.wow.runtime.command.CommandIntake
import me.ahoo.wow.runtime.command.CommandMessages
import me.ahoo.wow.runtime.node.SourceTopics
import me.ahoo.wow.runtime.wait.LocalSignalSender
import me.ahoo.wow.runtime.wait.SubscriptionDirectory
import me.ahoo.wow.runtime.wait.WaitCoordinator
import me.ahoo.wow.runtime.wait.WaitOptions
import me.ahoo.wow.runtime.wait.WaitRegistry
import me.ahoo.wow.spi.auth.Authorization
import me.ahoo.wow.spi.tenant.TenantPolicy
import me.ahoo.wow.spi.transport.EnvelopeCodec
import me.ahoo.wow.spi.wait.Origin
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.time.Duration.Companion.seconds

/**
 * #7745: a transformation's result is admitted as a request is, the backstop of the platform tenant with it (#7346): a
 * request for a type of no fixed tenant that a transformer turns into a command of a type the service fixes to
 * `(platform)` is refused from a caller of another tenant, at the gateway, before anything is decided or written to a
 * command topic; a caller of `(platform)` and the service's own call land there as before.
 */
class TransformedPlatformTenantTest {
    data class Register(val username: String)
    data class Registered(val username: String)
    data class OpenEntry(val name: String)
    data class EntryOpened(val name: String)
    data class OpenLedger(val owner: String)
    data class LedgerOpened(val owner: String)
    data class Import(val name: String)

    class Account
    class Entry
    class Ledger
    class Inbox

    /** The commands the decide functions ran. */
    private val decided = CopyOnWriteArrayList<Command<*>>()

    private val account: AggregateModel<Account> = aggregate(CONTEXT, "account") {
        initial { Account() }
        decide<Register>(Creation.ALLOWED) { _, body ->
            decided += command
            Decision.events(Registered(body.username))
        }
        evolve<Registered> { }
    }

    /** A catalog entry, of a type the service fixes to `(platform)`. */
    private val entry: AggregateModel<Entry> = aggregate(CONTEXT, "entry") {
        initial { Entry() }
        decide<OpenEntry>(Creation.ALLOWED) { _, body ->
            decided += command
            Decision.events(EntryOpened(body.name))
        }
        evolve<EntryOpened> { }
    }

    /** A ledger, of a type the service fixes to `ledgers`, a tenant that is not `(platform)`. */
    private val ledger: AggregateModel<Ledger> = aggregate(CONTEXT, "ledger") {
        initial { Ledger() }
        decide<OpenLedger>(Creation.ALLOWED) { _, body ->
            decided += command
            Decision.events(LedgerOpened(body.owner))
        }
        evolve<LedgerOpened> { }
    }

    /** An inbox, which mounts an import that no aggregate decides: its transformer gives the command that runs. */
    private val inbox: AggregateModel<Inbox> = aggregate(CONTEXT, "inbox") {
        initial { Inbox() }
        mount<Import>()
    }

    private val tenants = TenantPolicy {
        when (it) {
            entry.type -> Caller.PLATFORM_TENANT
            ledger.type -> "ledgers"
            else -> null
        }
    }

    private val register = account.commandType(Register::class.java)

    /** Registration as a catalog entry's opening: from a type of no fixed tenant into one fixed to `(platform)`. */
    private val toEntry = transformer(register) { input ->
        CommandTarget(entry.commandType(OpenEntry::class.java), OpenEntry((input.body as Register).username), "e-1")
    }

    /** Registration as a ledger's opening: into a type fixed to `ledgers`. */
    private val toLedger = transformer(register) { input ->
        CommandTarget(ledger.commandType(OpenLedger::class.java), OpenLedger((input.body as Register).username), "l-1")
    }

    /** A mounted import as a catalog entry's opening: from a command no aggregate decides into `(platform)`. */
    private val importToEntry = transformer(inbox.findMountedCommandType("$CONTEXT.inbox.Import")!!) { input ->
        CommandTarget(entry.commandType(OpenEntry::class.java), OpenEntry((input.body as Import).name), "e-1")
    }

    /** Registration of another account: the type stays, the aggregate changes. */
    private val toAccount = transformer(register) { input -> CommandTarget(register, input.body, "a-2") }

    private val log = InMemoryEventLog(partitions = 1)
    private val topics = InMemoryTopics(1).also { it.create(COMMANDS, 1) }
    private val waits = WaitRegistry()

    private fun coordinator(routed: Boolean) = WaitCoordinator(
        Executor(Kernel(log)),
        waits,
        SubscriptionDirectory.NONE,
        LocalSignalSender("node-1", waits),
        Origin("shop", "node-1", "127.0.0.1:9090"),
        WaitOptions(maxTimeout = 30.seconds),
        topicRouter = if (routed) TopicRouter(setOf(entry.type), COMMANDS, 1, topics) else null,
    )

    /** The commands the authorizer was asked about. */
    private val actions = CopyOnWriteArrayList<CommandAction>()

    private fun gateway(
        transformer: CommandTransformer,
        coordinator: WaitCoordinator = coordinator(routed = false),
        tenants: TenantPolicy = this.tenants,
        models: List<AggregateModel<*>> = listOf(account, entry, ledger),
        policies: WritePolicies = WritePolicies.NONE,
    ) = CommandGateway(
        ModelRegistry(models),
        mapOf(CONTEXT to coordinator),
        tenants = tenants,
        authorizer = CommandAuthorizer { _, action ->
            actions += action
            Authorization.Allowed
        },
        transformers = listOf(transformer),
        committed = CommittedRequests.NONE,
        policies = policies,
    )

    private fun register(caller: Caller, wait: WaitPlan = WaitPlan.COMMITTED) = ServerCommandRequest(
        context = CONTEXT,
        aggregate = "account",
        command = "Register",
        body = CommandBody.of("""{"username":"gina"}"""),
        caller = caller,
        aggregateId = "a-1",
        wait = wait,
    )

    /** A service's call [id] of Register, rooted in [root], acting for [acting]; one made for a caller when [asked]. */
    private fun called(root: String, acting: String?, asked: CallRequest? = null, id: String = "call-1") = register(
        Caller(subject = "service:basket", service = true),
    ).copyWith(
        call = CallContext(
            id,
            root,
            Scope("alice"),
            Causation("root-1", "root-1").takeIf { asked == null },
            Operator("alice", root),
            actingTenant = acting,
            request = asked,
        ),
    )

    /** Nothing ran and nothing was appended to the catalog entry in `(platform)`. */
    private suspend fun assertNothingAppended() {
        decided.assert().isEmpty()
        log.read(entry.type.ref(Caller.PLATFORM_TENANT, "e-1")).toList().assert().isEmpty()
    }

    /** The refusal of the backstop, in its words (`CallerAdmission.admit`), of a request transformed [from]. */
    private fun CommandResult.assertBackstop(
        tenant: String,
        from: TransformedFrom = TransformedFrom("$CONTEXT.account.Register", "a-1"),
    ) {
        status.assert().describedAs(toString()).isEqualTo(CommandResult.Status.REJECTED)
        error!!.code.assert().isEqualTo(FrameworkCodes.AUTH_FORBIDDEN)
        error!!.message.assert().isEqualTo(
            "A caller of tenant $tenant may not send a command into tenant (platform), which takes commands only " +
                "from callers of that tenant and from the service's own code.",
        )
        transformedFrom.assert().isEqualTo(from)
    }

    @Test
    fun `a caller of another tenant whose request becomes a command fixed to the platform tenant is forbidden`(): Unit =
        runBlocking {
            gateway(toEntry).execute(register(alice)).assertBackstop(TENANT)
            assertNothingAppended()
            // Refused before the result is authorized: the authorizer was asked of the request alone.
            actions.map { it.type }.assert().containsExactly(register)
        }

    @Test
    fun `whatever its roles and reach say`(): Unit = runBlocking {
        val operator = alice.copyWith(crossScope = true, attributes = mapOf(Caller.ROLES to listOf("platform-admin")))
        gateway(toEntry).execute(register(operator)).assertBackstop(TENANT)
        assertNothingAppended()
    }

    @Test
    fun `a cross-scope caller naming a target of another scope and no tenant is forbidden alike`(): Unit = runBlocking {
        val elsewhere = register(alice.copyWith(crossScope = true))
            .copyWith(targetScope = TargetScope.of(scope = Scope("bob")))
        gateway(toEntry).execute(elsewhere).assertBackstop(TENANT)
        assertNothingAppended()
    }

    @Test
    fun `a target the service reserves, naming no tenant, is forbidden alike`(): Unit = runBlocking {
        val shared = TargetScope.of(scope = Scope("(shared)"))
        val gateway = gateway(toEntry, tenants = tenants.withReserved(listOf(shared)))
        gateway.execute(register(alice).copyWith(targetScope = shared)).assertBackstop(TENANT)
        assertNothingAppended()
    }

    @Test
    fun `a result whose write policy does not hold the target's owner is refused under another tenant's`(): Unit =
        runBlocking {
            // #8499: the result is admitted by its own type's policy, not the request's: an account no policy governs
            // becomes a ledger whose policy lets every caller change it, which acme's reserved (team) does not open to
            // a caller of another tenant.
            val team = TargetScope.of(TENANT, Scope("(team)"))
            val anyone = accessPolicy<Ledger> { readWrite { allowAll() } }
            val unfixed = TenantPolicy.CALLERS.withReserved(listOf(team))
            val gateway = gateway(
                toLedger,
                tenants = unfixed,
                policies = WritePolicies { type -> anyone.takeIf { type == ledger.type } },
            )
            val gina = Caller("globex", Scope("gina"), subject = "gina")
            val result = gateway.execute(register(gina).copyWith(targetScope = team))
            result.status.assert().describedAs(result.toString()).isEqualTo(CommandResult.Status.REJECTED)
            result.error!!.code.assert().isEqualTo(FrameworkCodes.AUTH_FORBIDDEN)
            result.error!!.message.assert()
                .isEqualTo(TenantPolicy.notRestrictedByOwner(team, ledger.type, Ownership.OWNER))
            decided.assert().isEmpty()
        }

    @Test
    fun `a mounted command that becomes a command fixed to the platform tenant is forbidden alike`(): Unit =
        runBlocking {
            val import = ServerCommandRequest(
                context = CONTEXT,
                aggregate = "inbox",
                command = "Import",
                body = CommandBody.of("""{"name":"gina"}"""),
                caller = alice,
                wait = WaitPlan.COMMITTED,
            )
            gateway(importToEntry, models = listOf(account, entry, ledger, inbox)).execute(import)
                .assertBackstop(TENANT, TransformedFrom("$CONTEXT.inbox.Import"))
            assertNothingAppended()
        }

    /**
     * The application's own code that sends through the node's own client with its default caller, the anonymous one
     * of the default tenant, or as a service identity without a call, is a caller's request: refused alike. Its way
     * out is the service's own command with no caller (a saga's, a timer's).
     */
    @Test
    fun `the node's own client's default caller, and a service identity without a call, are forbidden alike`(): Unit =
        runBlocking {
            val gateway = gateway(toEntry)
            val rejected = assertThrows<CommandRejectedException> {
                InProcessCommandClient(gateway).wait(CommandRequest.of(Register("gina"), aggregateId = "a-1"))
            }
            rejected.result.assertBackstop(Caller.DEFAULT_TENANT)
            gateway.execute(register(Caller(subject = "service:basket", service = true)))
                .assertBackstop(Caller.DEFAULT_TENANT)
            assertNothingAppended()
        }

    /**
     * A result that is not admitted is the request's refusal: it names the request's aggregate and function, not the
     * result's, whether the backstop refused it or the tenant its type is fixed to.
     */
    @Test
    fun `a result that is not admitted is refused as the request, its ref and function the request's`(): Unit =
        runBlocking {
            val forbidden = gateway(toEntry).execute(register(alice))
            forbidden.ref.assert().isEqualTo(account.type.ref(TENANT, "a-1"))
            forbidden.function.processor.assert().isEqualTo("account")
            forbidden.function.name.assert().isEqualTo("Register")
            val elsewhere = register(alice.copyWith(crossScope = true))
                .copyWith(targetScope = TargetScope.of("other", Scope("alice")))
            val conflict = gateway(toLedger).execute(elsewhere)
            conflict.error!!.code.assert().isEqualTo(FrameworkCodes.COMMAND_MALFORMED)
            conflict.ref.assert().isEqualTo(account.type.ref("other", "a-1"))
            conflict.function.processor.assert().isEqualTo("account")
            conflict.function.name.assert().isEqualTo("Register")
            decided.assert().isEmpty()
        }

    @Test
    fun `a call made for a caller of another tenant is that caller's request, forbidden alike`(): Unit = runBlocking {
        gateway(toEntry).execute(called(TENANT, acting = null, asked = CallRequest())).assertBackstop(TENANT)
        assertNothingAppended()
    }

    @Test
    fun `a caller of the platform tenant lands there`(): Unit = runBlocking {
        val result = gateway(toEntry).execute(register(ops))
        result.status.assert().describedAs(result.toString()).isEqualTo(CommandResult.Status.SUCCEEDED)
        decided.single().ref.assert().isEqualTo(entry.type.ref(Caller.PLATFORM_TENANT, "e-1"))
    }

    @Test
    fun `the service's own call lands there as before, a saga's acting for its tenant and one rooted there`(): Unit =
        runBlocking {
            val gateway = gateway(toEntry)
            // A saga's call acting for its root's tenant names none, so the type's fixed tenant is the one (#7509).
            val saga = gateway.execute(called(TENANT, acting = TENANT))
            saga.status.assert().describedAs(saga.toString()).isEqualTo(CommandResult.Status.SUCCEEDED)
            // The service's own call, rooted in the platform tenant, with no acting tenant said.
            val own = gateway.execute(called(Caller.PLATFORM_TENANT, acting = null, id = "call-2"))
            own.status.assert().describedAs(own.toString()).isEqualTo(CommandResult.Status.SUCCEEDED)
            decided.map { it.ref.tenantId }.assert().containsExactly(Caller.PLATFORM_TENANT, Caller.PLATFORM_TENANT)
            decided.forEach { it.caller.assert().isNull() }
        }

    @Test
    fun `a result of the request's own type, or of a type fixed to another tenant, is unchanged`(): Unit = runBlocking {
        val same = gateway(toAccount).execute(register(alice))
        same.status.assert().describedAs(same.toString()).isEqualTo(CommandResult.Status.SUCCEEDED)
        val fixed = gateway(toLedger).execute(register(alice))
        fixed.status.assert().describedAs(fixed.toString()).isEqualTo(CommandResult.Status.SUCCEEDED)
        decided.map { it.ref }.assert().containsExactly(
            account.type.ref(TENANT, "a-2"),
            ledger.type.ref("ledgers", "l-1"),
        )
    }

    /**
     * A command routed through the command topic records its caller acting where it lands (`actingCaller`), so the
     * intake's second admission of it sees a caller of `(platform)` and cannot refuse it: the refusal is the gateway's,
     * and nothing reaches the topic. A caller of `(platform)` is written there and runs at the intake.
     */
    @Test
    fun `a topic-routed result is refused at the gateway and nothing reaches the topic`(): Unit = runBlocking {
        val coordinator = coordinator(routed = true)
        val gateway = gateway(toEntry, coordinator)
        gateway.execute(register(alice, WaitPlan.ACCEPTED)).assertBackstop(TENANT)
        topics.messages(COMMANDS).assert().isEmpty()

        val accepted = gateway.execute(register(ops, WaitPlan.ACCEPTED))
        accepted.status.assert().describedAs(accepted.toString()).isEqualTo(CommandResult.Status.SUCCEEDED)
        val wire = CommandMessages.commandOf(EnvelopeCodec.decode(topics.messages(COMMANDS).single().value))
        val sources = SourceTopics(topics, "", topics, intake = true)
        CommandIntake(CONTEXT, listOf(account, entry, ledger), coordinator, sources, admissionOf(tenants = tenants))
            .execute(wire, null)
        decided.single().ref.assert().isEqualTo(entry.type.ref(Caller.PLATFORM_TENANT, "e-1"))
        decided.single().caller!!.tenantId.assert().isEqualTo(Caller.PLATFORM_TENANT)
    }

    private fun transformer(input: CommandType, transform: suspend (CommandInput) -> CommandTarget) =
        object : CommandTransformer {
            override val input: CommandType = input

            override suspend fun transform(input: CommandInput): CommandTarget = transform(input)
        }

    private companion object {
        const val CONTEXT = "shop"
        const val TENANT = "acme"
        const val COMMANDS = "wow.shop.commands"
        val alice = Caller(TENANT, Scope("alice"), subject = "alice")
        val ops = Caller(Caller.PLATFORM_TENANT, subject = "ops", crossScope = true)
    }
}
